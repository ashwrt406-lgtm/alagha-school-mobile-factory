package iq.edu.alagha.schoolapp;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.os.Build;
import android.os.IBinder;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.app.ServiceCompat;

import org.json.JSONObject;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

/**
 * Persistent lightweight Foreground Service maintaining a Hibernatable WebSocket
 * to Cloudflare Durable Objects (`/ws/native-push`) so school alerts arrive in <1s
 * even when the user closes the app from Recents or locks the screen.
 */
public class NotificationPushService extends Service {

    public static final int SERVICE_NOTIFICATION_ID = 77001;
    public static final String ACTION_START = "iq.edu.alagha.schoolapp.ACTION_START_PUSH_SERVICE";
    public static final String ACTION_RECONNECT = "iq.edu.alagha.schoolapp.ACTION_RECONNECT_PUSH_SERVICE";
    public static final String ACTION_STOP = "iq.edu.alagha.schoolapp.ACTION_STOP_PUSH_SERVICE";

    private static volatile boolean serviceRunning = false;

    private OkHttpClient httpClient;
    private ScheduledExecutorService scheduler;
    private ScheduledFuture<?> reconnectFuture;
    private ScheduledFuture<?> heartbeatFuture;
    private ScheduledFuture<?> backupPollFuture;
    private ConnectivityManager connectivityManager;
    private ConnectivityManager.NetworkCallback networkCallback;

    private volatile WebSocket activeSocket;
    private volatile boolean socketOpen = false;
    private volatile String activeToken = "";
    private volatile boolean destroyed = false;
    private long reconnectDelayMs = 3_000L;

    public static boolean isRunning() {
        return serviceRunning;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        destroyed = false;

        httpClient = new OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .pingInterval(25, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build();

        scheduler = Executors.newSingleThreadScheduledExecutor();
        registerNetworkMonitor();
    }

    @Override
    public int onStartCommand(@Nullable Intent intent, int flags, int startId) {
        promoteToForeground();

        String action = intent != null ? intent.getAction() : ACTION_START;
        if (ACTION_STOP.equals(action)
            || !PushNotificationHelper.isEnabled(this)
            || !PushNotificationHelper.hasNotificationPermission(this)) {
            serviceRunning = false;
            closeSocketQuietly("Stopped");
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }

        serviceRunning = true;
        boolean forceReconnect = ACTION_RECONNECT.equals(action);
        String currentToken = PushNotificationHelper.getPollToken(this);
        if (!currentToken.equals(activeToken)) {
            forceReconnect = true;
        }

        final boolean shouldReconnect = forceReconnect;
        scheduler.execute(() -> {
            ensurePeriodicTasks();
            if (shouldReconnect || activeSocket == null) {
                reconnectDelayMs = 3_000L;
                connectWebSocket();
            }
        });

        return START_STICKY;
    }

    private void promoteToForeground() {
        try {
            int fgsType = 0;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING;
            }
            ServiceCompat.startForeground(
                this,
                SERVICE_NOTIFICATION_ID,
                PushNotificationHelper.buildServiceNotification(this),
                fgsType
            );
        } catch (Throwable ignored) {}
    }

    private void registerNetworkMonitor() {
        try {
            connectivityManager = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (connectivityManager == null) return;
            networkCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(@NonNull Network network) {
                    if (destroyed || scheduler == null || scheduler.isShutdown()) return;
                    scheduler.execute(() -> {
                        if (!socketOpen && PushNotificationHelper.isEnabled(getApplicationContext())) {
                            reconnectDelayMs = 3_000L;
                            connectWebSocket();
                        }
                    });
                }
            };
            connectivityManager.registerDefaultNetworkCallback(networkCallback);
        } catch (Throwable ignored) {}
    }

    private void ensurePeriodicTasks() {
        if (destroyed || scheduler == null || scheduler.isShutdown()) return;
        if (heartbeatFuture == null || heartbeatFuture.isCancelled()) {
            heartbeatFuture = scheduler.scheduleWithFixedDelay(() -> {
                if (destroyed) return;
                WebSocket ws = activeSocket;
                if (ws != null && socketOpen) {
                    try {
                        ws.send("ping");
                    } catch (Throwable ignored) {}
                } else if (PushNotificationHelper.isEnabled(getApplicationContext())) {
                    connectWebSocket();
                }
            }, 45, 45, TimeUnit.SECONDS);
        }
        if (backupPollFuture == null || backupPollFuture.isCancelled()) {
            backupPollFuture = scheduler.scheduleWithFixedDelay(() -> {
                if (destroyed) return;
                if (PushNotificationHelper.isEnabled(getApplicationContext())) {
                    PushNotificationHelper.pollServerOnce(getApplicationContext());
                }
            }, 180, 180, TimeUnit.SECONDS);
        }
    }

    private synchronized void connectWebSocket() {
        if (destroyed) return;
        Context appCtx = getApplicationContext();
        if (!PushNotificationHelper.isEnabled(appCtx) || !PushNotificationHelper.hasNotificationPermission(appCtx)) {
            serviceRunning = false;
            closeSocketQuietly("Disabled");
            stopSelf();
            return;
        }

        cancelReconnectTimer();
        closeSocketQuietly("Reconnecting");

        String wsUrl = PushNotificationHelper.buildWebSocketUrl(appCtx);
        String token = PushNotificationHelper.getPollToken(appCtx);
        String slug = PushNotificationHelper.getSchoolSlug(appCtx);
        if (wsUrl.isEmpty() || token.isEmpty()) {
            return;
        }

        activeToken = token;
        Request req = new Request.Builder()
            .url(wsUrl)
            .header("Authorization", "Bearer " + token)
            .header("X-School-Slug", slug)
            .header("User-Agent", "AlaghaNativeApp/3.0 (Android)")
            .build();

        socketOpen = false;
        activeSocket = httpClient.newWebSocket(req, new WebSocketListener() {
            @Override
            public void onOpen(@NonNull WebSocket webSocket, @NonNull Response response) {
                if (webSocket != activeSocket) return;
                socketOpen = true;
                reconnectDelayMs = 3_000L;
            }

            @Override
            public void onMessage(@NonNull WebSocket webSocket, @NonNull String text) {
                if (destroyed || "pong".equals(text)) return;
                handleIncomingMessage(text);
            }

            @Override
            public void onClosing(@NonNull WebSocket webSocket, int code, @NonNull String reason) {
                try {
                    webSocket.close(1000, null);
                } catch (Throwable ignored) {}
            }

            @Override
            public void onClosed(@NonNull WebSocket webSocket, int code, @NonNull String reason) {
                if (webSocket != activeSocket) return;
                socketOpen = false;
                activeSocket = null;
                if (!destroyed && code != 1000 && PushNotificationHelper.isEnabled(getApplicationContext())) {
                    scheduleReconnect();
                }
            }

            @Override
            public void onFailure(@NonNull WebSocket webSocket, @NonNull Throwable t, @Nullable Response response) {
                if (webSocket != activeSocket) return;
                socketOpen = false;
                activeSocket = null;
                Context ctx = getApplicationContext();
                if (response != null && response.code() == 401) {
                    PushNotificationHelper.clearRegistration(ctx);
                    serviceRunning = false;
                    stopSelf();
                    return;
                }
                if (!destroyed && PushNotificationHelper.isEnabled(ctx)) {
                    // Quick HTTP catch-up while waiting to reconnect WebSocket
                    if (scheduler != null && !scheduler.isShutdown()) {
                        scheduler.schedule(() -> PushNotificationHelper.pollServerOnce(ctx), 4, TimeUnit.SECONDS);
                    }
                    scheduleReconnect();
                }
            }
        });
    }

    private void handleIncomingMessage(String text) {
        try {
            JSONObject packet = new JSONObject(text);
            String type = packet.optString("type", "");
            Context appCtx = getApplicationContext();

            if ("push".equals(type)) {
                JSONObject item = packet.optJSONObject("item");
                if (item == null) return;
                long itemId = item.optLong("id", 0L);
                if (!PushNotificationHelper.markEventDeliveredIfNewer(appCtx, itemId)) {
                    return;
                }
                String title = item.optString("title", BuildConfig.SCHOOL_NAME);
                String body = item.optString("body", "");
                String targetUrl = item.optString("url", BuildConfig.SCHOOL_URL);
                String tag = item.optString("tag", "alagha-item-" + itemId);
                PushNotificationHelper.showNotification(appCtx, title, body, targetUrl, tag);
            } else if ("sync".equals(type)) {
                long lastId = packet.optLong("lastId", 0L);
                PushNotificationHelper.advanceLastEventId(appCtx, lastId);
            }
        } catch (Throwable ignored) {}
    }

    private void cancelReconnectTimer() {
        if (reconnectFuture != null) {
            reconnectFuture.cancel(false);
            reconnectFuture = null;
        }
    }

    private void scheduleReconnect() {
        if (destroyed || scheduler == null || scheduler.isShutdown()) return;
        cancelReconnectTimer();
        long delay = reconnectDelayMs;
        reconnectDelayMs = Math.min(30_000L, reconnectDelayMs * 2L);
        reconnectFuture = scheduler.schedule(this::connectWebSocket, delay, TimeUnit.MILLISECONDS);
    }

    private synchronized void closeSocketQuietly(String reason) {
        socketOpen = false;
        WebSocket ws = activeSocket;
        activeSocket = null;
        if (ws != null) {
            try {
                ws.close(1000, reason);
            } catch (Throwable ignored) {
                try {
                    ws.cancel();
                } catch (Throwable ignored2) {}
            }
        }
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        super.onTaskRemoved(rootIntent);
        Context appCtx = getApplicationContext();
        if (PushNotificationHelper.isEnabled(appCtx) && PushNotificationHelper.hasNotificationPermission(appCtx)) {
            // Ensure watchdog fires promptly if OEM kills task on swipe-away from Recents
            PushNotificationHelper.scheduleWatchdogAlarm(appCtx, 4_000L);
            PushNotificationHelper.enqueueImmediateCatchupWork(appCtx);
        }
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        serviceRunning = false;
        cancelReconnectTimer();
        if (heartbeatFuture != null) heartbeatFuture.cancel(false);
        if (backupPollFuture != null) backupPollFuture.cancel(false);
        closeSocketQuietly("Service destroyed");

        if (connectivityManager != null && networkCallback != null) {
            try {
                connectivityManager.unregisterNetworkCallback(networkCallback);
            } catch (Throwable ignored) {}
            networkCallback = null;
        }
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
        if (httpClient != null) {
            try {
                httpClient.dispatcher().executorService().shutdown();
                httpClient.connectionPool().evictAll();
            } catch (Throwable ignored) {}
        }

        Context appCtx = getApplicationContext();
        if (PushNotificationHelper.isEnabled(appCtx) && PushNotificationHelper.hasNotificationPermission(appCtx)) {
            PushNotificationHelper.scheduleWatchdogAlarm(appCtx, 15_000L);
        }
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
