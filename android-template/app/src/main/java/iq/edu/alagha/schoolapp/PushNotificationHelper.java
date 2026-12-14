package iq.edu.alagha.schoolapp;

import android.Manifest;
import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.media.AudioAttributes;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Base64;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;
import androidx.work.Constraints;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.OutOfQuotaPolicy;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import com.google.firebase.FirebaseApp;
import com.google.firebase.messaging.FirebaseMessaging;

public final class PushNotificationHelper {

    private static final String PREFS_NAME = "alagha_native_push_v1";
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_POLL_URL = "poll_url";
    private static final String KEY_SCHOOL_SLUG = "school_slug";
    private static final String KEY_POLL_TOKEN = "poll_token";
    private static final String KEY_ACCOUNT_IDENTITY = "account_identity";
    private static final String KEY_LAST_EVENT_ID = "last_event_id";
    private static final String KEY_DEVICE_ID = "device_id";
    private static final String KEY_FCM_TOKEN = "fcm_token";
    private static final String KEY_FCM_SERVER_ACTIVE = "fcm_server_active";

    public interface FcmTokenCallback {
        void onResult(String token);
    }

    public static final String CHANNEL_ID = "alagha_school_alerts_v1";
    public static final String SERVICE_CHANNEL_ID = "alagha_push_service_status_v2";
    private static final String WORK_NAME = "alagha_school_push_poll_work";
    private static final int ALARM_REQUEST_CODE = 77101;
    private static final int SERVICE_CONTENT_REQUEST_CODE = 77102;
    private static final long ALARM_INTERVAL_CONNECTED_MS = 90_000L;
    private static final long ALARM_INTERVAL_FALLBACK_MS = 45_000L;

    private static final Object POLL_LOCK = new Object();
    private static volatile String lastError = "";

    public static String getLastError() {
        return lastError != null ? lastError : "";
    }

    public static void setLastError(String err) {
        lastError = err != null ? err : "";
    }

    private PushNotificationHelper() {}

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public static String getOrCreateDeviceId(Context context) {
        SharedPreferences p = prefs(context);
        String existing = p.getString(KEY_DEVICE_ID, "");
        if (existing != null && existing.length() >= 8) {
            return existing;
        }
        String created = UUID.randomUUID().toString();
        p.edit().putString(KEY_DEVICE_ID, created).commit();
        return created;
    }

    public static boolean isEnabled(Context context) {
        SharedPreferences p = prefs(context);
        return p.getBoolean(KEY_ENABLED, false)
            && !p.getString(KEY_POLL_TOKEN, "").isEmpty()
            && !p.getString(KEY_POLL_URL, "").isEmpty();
    }

    public static String getPollUrl(Context context) {
        return prefs(context).getString(KEY_POLL_URL, "");
    }

    public static String getPollToken(Context context) {
        return prefs(context).getString(KEY_POLL_TOKEN, "");
    }

    public static String getSchoolSlug(Context context) {
        return prefs(context).getString(KEY_SCHOOL_SLUG, BuildConfig.SCHOOL_SLUG);
    }

    public static long getLastEventId(Context context) {
        return prefs(context).getLong(KEY_LAST_EVENT_ID, 0L);
    }

    public static boolean isFirebaseConfigured(Context context) {
        try {
            Context appCtx = context.getApplicationContext();
            if (!FirebaseApp.getApps(appCtx).isEmpty()) {
                return true;
            }
            return FirebaseApp.initializeApp(appCtx) != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static String getFcmToken(Context context) {
        String val = prefs(context).getString(KEY_FCM_TOKEN, "");
        return val != null ? val.trim() : "";
    }

    public static void saveFcmToken(Context context, String token) {
        String clean = token != null ? token.trim() : "";
        if (clean.length() < 20) return;
        prefs(context).edit().putString(KEY_FCM_TOKEN, clean).commit();
    }

    public static boolean isFcmServerActive(Context context) {
        return prefs(context).getBoolean(KEY_FCM_SERVER_ACTIVE, false);
    }

    public static void setFcmServerActive(Context context, boolean active) {
        Context appCtx = context.getApplicationContext();
        prefs(appCtx).edit().putBoolean(KEY_FCM_SERVER_ACTIVE, active).commit();
        if (active && isFcmModeActive(appCtx)) {
            stopPushService(appCtx);
            cancelWatchdogAlarm(appCtx);
        }
    }

    public static boolean isFcmModeActive(Context context) {
        Context appCtx = context.getApplicationContext();
        return isFirebaseConfigured(appCtx)
            && !getFcmToken(appCtx).isEmpty()
            && isFcmServerActive(appCtx);
    }

    public static void fetchFcmTokenAsync(Context context, FcmTokenCallback callback) {
        Context appCtx = context.getApplicationContext();
        if (!isFirebaseConfigured(appCtx)) {
            if (callback != null) callback.onResult("");
            return;
        }
        try {
            FirebaseMessaging.getInstance().getToken().addOnCompleteListener(task -> {
                String token = "";
                if (task.isSuccessful() && task.getResult() != null) {
                    token = task.getResult().trim();
                    if (token.length() >= 20) {
                        saveFcmToken(appCtx, token);
                    }
                }
                if (callback != null) {
                    callback.onResult(token);
                }
            });
        } catch (Throwable ignored) {
            if (callback != null) callback.onResult(getFcmToken(appCtx));
        }
    }

    public static String buildTokenRefreshUrl(Context context) {
        String pollUrl = getPollUrl(context);
        if (pollUrl == null || pollUrl.trim().isEmpty()) return "";
        String clean = pollUrl.trim();
        int qIdx = clean.indexOf('?');
        if (qIdx >= 0) {
            clean = clean.substring(0, qIdx);
        }
        if (clean.endsWith("/api/push/native/poll")) {
            return clean.substring(0, clean.length() - "/api/push/native/poll".length()) + "/api/push/native/token";
        }
        try {
            URL parsed = new URL(clean);
            int port = parsed.getPort();
            String hostPort = port > 0 ? (parsed.getHost() + ":" + port) : parsed.getHost();
            return parsed.getProtocol() + "://" + hostPort + "/api/push/native/token";
        } catch (Throwable ignored) {
            return "";
        }
    }

    public static boolean syncFcmTokenToServer(Context context, String rawToken) {
        Context appCtx = context.getApplicationContext();
        String token = (rawToken != null && !rawToken.trim().isEmpty()) ? rawToken.trim() : getFcmToken(appCtx);
        if (token.length() < 20 || !isEnabled(appCtx)) return false;

        String endpoint = buildTokenRefreshUrl(appCtx);
        String pollToken = getPollToken(appCtx);
        String slug = getSchoolSlug(appCtx);
        if (endpoint.isEmpty() || pollToken.isEmpty()) return false;

        HttpURLConnection conn = null;
        try {
            URL url = new URL(endpoint);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(7_000);
            conn.setReadTimeout(8_000);
            conn.setDoOutput(true);
            conn.setUseCaches(false);
            conn.setRequestProperty("Authorization", "Bearer " + pollToken);
            conn.setRequestProperty("X-School-Slug", slug);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", "AlaghaNativeApp/4.0 (Android)");

            JSONObject body = new JSONObject();
            body.put("fcm_token", token);
            body.put("platform", "android");
            body.put("app_version", "4.0");
            byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);

            OutputStream os = conn.getOutputStream();
            os.write(bytes);
            os.flush();
            os.close();

            int status = conn.getResponseCode();
            if (status >= 200 && status < 300) {
                InputStream is = conn.getInputStream();
                BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) {
                    sb.append(line);
                }
                reader.close();
                JSONObject resJson = new JSONObject(sb.toString());
                boolean serverActive = resJson.optBoolean("fcmEnabledOnServer", false);
                if (serverActive) {
                    setFcmServerActive(appCtx, true);
                }
                return resJson.optBoolean("ok", true);
            }
            return false;
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    public static String buildWebSocketUrl(Context context) {
        String pollUrl = getPollUrl(context);
        if (pollUrl == null || pollUrl.trim().isEmpty()) return "";
        String wsUrl = pollUrl.trim();
        if (wsUrl.startsWith("https://")) {
            wsUrl = "wss://" + wsUrl.substring("https://".length());
        } else if (wsUrl.startsWith("http://")) {
            wsUrl = "ws://" + wsUrl.substring("http://".length());
        }
        int qIdx = wsUrl.indexOf('?');
        if (qIdx >= 0) {
            wsUrl = wsUrl.substring(0, qIdx);
        }
        if (wsUrl.endsWith("/api/push/native/poll")) {
            wsUrl = wsUrl.substring(0, wsUrl.length() - "/api/push/native/poll".length()) + "/ws/native-push";
        } else if (!wsUrl.endsWith("/ws/native-push")) {
            try {
                URL parsed = new URL(pollUrl.trim());
                String scheme = "http".equalsIgnoreCase(parsed.getProtocol()) ? "ws" : "wss";
                int port = parsed.getPort();
                String hostPort = port > 0 ? (parsed.getHost() + ":" + port) : parsed.getHost();
                wsUrl = scheme + "://" + hostPort + "/ws/native-push";
            } catch (Throwable ignored) {
                return "";
            }
        }
        return wsUrl + "?after=" + getLastEventId(context);
    }

    public static boolean hasNotificationPermission(Context context) {
        Context appCtx = context.getApplicationContext();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(appCtx, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
                return false;
            }
        }
        return NotificationManagerCompat.from(appCtx).areNotificationsEnabled();
    }

    public static boolean isIgnoringBatteryOptimizations(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true;
        try {
            PowerManager pm = (PowerManager) context.getApplicationContext().getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(context.getApplicationContext().getPackageName());
        } catch (Throwable ignored) {
            return true;
        }
    }

    public static boolean canScheduleExactAlarms(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true;
        try {
            AlarmManager am = (AlarmManager) context.getApplicationContext().getSystemService(Context.ALARM_SERVICE);
            return am != null && am.canScheduleExactAlarms();
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static String getDiagnosticsJson(Context context) {
        Context appCtx = context.getApplicationContext();
        try {
            JSONObject obj = new JSONObject();
            boolean fcmAvail = isFirebaseConfigured(appCtx);
            boolean hasFcmToken = !getFcmToken(appCtx).isEmpty();
            boolean fcmSrvActive = isFcmServerActive(appCtx);
            boolean fcmActive = fcmAvail && hasFcmToken && fcmSrvActive;
            obj.put("platform", "android");
            obj.put("hasPermission", hasNotificationPermission(appCtx));
            obj.put("isRegistered", isEnabled(appCtx));
            obj.put("isServiceRunning", NotificationPushService.isRunning());
            obj.put("isSocketConnected", NotificationPushService.isSocketConnected());
            obj.put("isIgnoringBatteryOptimizations", isIgnoringBatteryOptimizations(appCtx));
            obj.put("canScheduleExactAlarms", canScheduleExactAlarms(appCtx));
            obj.put("fcmAvailable", fcmAvail);
            obj.put("hasFcmToken", hasFcmToken);
            obj.put("fcmServerActive", fcmSrvActive);
            obj.put("fcmActive", fcmActive);
            obj.put("deliveryMode", fcmActive ? "fcm" : "websocket_service");
            obj.put("appVersion", "4.0");
            obj.put("lastEventId", getLastEventId(appCtx));
            obj.put("manufacturer", Build.MANUFACTURER != null ? Build.MANUFACTURER : "");
            obj.put("lastError", getLastError());
            return obj.toString();
        } catch (Throwable ignored) {
            return "{}";
        }
    }

    public static void openOemBackgroundSettings(Context context) {
        String pkg = context.getPackageName();
        String mfr = Build.MANUFACTURER != null ? Build.MANUFACTURER.toLowerCase() : "";
        Intent[] oemIntents;

        if (mfr.contains("xiaomi") || mfr.contains("redmi") || mfr.contains("poco")) {
            oemIntents = new Intent[]{
                new Intent().setComponent(new ComponentName(
                    "com.miui.securitycenter",
                    "com.miui.permcenter.autostart.AutoStartManagementActivity"
                )),
                new Intent().setComponent(new ComponentName(
                    "com.miui.powerkeeper",
                    "com.miui.powerkeeper.ui.HiddenAppsConfigActivity"
                )).putExtra("package_name", pkg).putExtra("package_label", BuildConfig.SCHOOL_NAME)
            };
        } else if (mfr.contains("huawei") || mfr.contains("honor")) {
            oemIntents = new Intent[]{
                new Intent().setComponent(new ComponentName(
                    "com.huawei.systemmanager",
                    "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"
                )),
                new Intent().setComponent(new ComponentName(
                    "com.huawei.systemmanager",
                    "com.huawei.systemmanager.optimize.process.ProtectActivity"
                ))
            };
        } else if (mfr.contains("oppo") || mfr.contains("realme") || mfr.contains("oneplus")) {
            oemIntents = new Intent[]{
                new Intent().setComponent(new ComponentName(
                    "com.coloros.safecenter",
                    "com.coloros.safecenter.permission.startup.StartupAppListActivity"
                )),
                new Intent().setComponent(new ComponentName(
                    "com.oplus.battery",
                    "com.oplus.powermanager.fuelgaue.PowerUsageModelActivity"
                ))
            };
        } else if (mfr.contains("vivo") || mfr.contains("iqoo")) {
            oemIntents = new Intent[]{
                new Intent().setComponent(new ComponentName(
                    "com.vivo.permissionmanager",
                    "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"
                )),
                new Intent().setComponent(new ComponentName(
                    "com.iqoo.secure",
                    "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"
                ))
            };
        } else {
            oemIntents = new Intent[0];
        }

        for (Intent candidate : oemIntents) {
            try {
                candidate.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(candidate);
                return;
            } catch (Throwable ignored) {}
        }

        try {
            Intent details = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            details.setData(Uri.fromParts("package", pkg, null));
            details.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(details);
        } catch (Throwable ignored) {}
    }

    public static void ensureChannel(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        Context appCtx = context.getApplicationContext();
        NotificationManager nm = (NotificationManager) appCtx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;

        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                "إشعارات " + BuildConfig.SCHOOL_NAME,
                NotificationManager.IMPORTANCE_HIGH
            );
            channel.setDescription("إشعارات الرسائل والتبليغات والواجبات والدرجات لـ " + BuildConfig.SCHOOL_NAME);
            channel.enableVibration(true);
            channel.setVibrationPattern(new long[]{0, 180, 90, 180});
            channel.enableLights(true);
            channel.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);

            Uri soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
            if (soundUri != null) {
                AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build();
                channel.setSound(soundUri, attrs);
            }

            nm.createNotificationChannel(channel);
        }

        if (nm.getNotificationChannel(SERVICE_CHANNEL_ID) == null) {
            NotificationChannel svcChannel = new NotificationChannel(
                SERVICE_CHANNEL_ID,
                "خدمة استلام الإشعارات الفورية",
                NotificationManager.IMPORTANCE_LOW
            );
            svcChannel.setDescription("إبقاء الاتصال الفوري مفعّلاً لاستلام إشعارات " + BuildConfig.SCHOOL_NAME + " حتى عند إغلاق التطبيق");
            svcChannel.setShowBadge(false);
            svcChannel.enableVibration(false);
            svcChannel.enableLights(false);
            svcChannel.setSound(null, null);
            svcChannel.setLockscreenVisibility(Notification.VISIBILITY_SECRET);
            nm.createNotificationChannel(svcChannel);
        }
    }

    public static Notification buildServiceNotification(Context context) {
        Context appCtx = context.getApplicationContext();
        ensureChannel(appCtx);

        Intent openIntent = new Intent(appCtx, MainActivity.class);
        openIntent.setAction(Intent.ACTION_MAIN);
        openIntent.addCategory(Intent.CATEGORY_LAUNCHER);
        openIntent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_NEW_TASK);

        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            piFlags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent contentIntent = PendingIntent.getActivity(appCtx, SERVICE_CONTENT_REQUEST_CODE, openIntent, piFlags);

        int accentColor = Color.parseColor("#10896B");
        try {
            accentColor = Color.parseColor(BuildConfig.PRIMARY_HEX);
        } catch (Throwable ignored) {}

        return new NotificationCompat.Builder(appCtx, SERVICE_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_notify)
            .setColor(accentColor)
            .setContentTitle(BuildConfig.SCHOOL_NAME)
            .setContentText("متصل لاستلام الإشعارات الفورية")
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setOngoing(true)
            .setSilent(true)
            .setShowWhen(false)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(contentIntent)
            .build();
    }

    private static String extractTokenIdentity(String pollToken, String fallbackSlug) {
        if (pollToken == null || pollToken.isEmpty()) return "";
        try {
            String[] parts = pollToken.split("\\.");
            if (parts.length == 3) {
                byte[] decoded = Base64.decode(parts[1], Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
                JSONObject claims = new JSONObject(new String(decoded, StandardCharsets.UTF_8));
                return claims.optInt("school_id", 0)
                    + ":" + claims.optString("role", "")
                    + ":" + claims.optString("user_id", "")
                    + ":" + claims.optString("student_id", "")
                    + ":" + claims.optString("class_id", "")
                    + ":" + claims.optString("teacher_id", "");
            }
        } catch (Throwable ignored) {}
        return fallbackSlug != null ? fallbackSlug : "";
    }

    /**
     * Persists native push registration synchronously to disk.
     * Compares decoded account identity rather than raw JWT string so re-syncing
     * on app resume never wipes lastEventId or tears down a healthy WebSocket.
     * @return true if the logged-in account identity actually changed.
     */
    public static boolean saveRegistration(
        Context context,
        String pollUrl,
        String schoolSlug,
        String pollToken,
        long lastEventId,
        boolean enabled
    ) {
        synchronized (POLL_LOCK) {
            SharedPreferences p = prefs(context);
            String cleanToken = pollToken != null ? pollToken.trim() : "";
            String cleanSlug = schoolSlug != null ? schoolSlug.trim() : BuildConfig.SCHOOL_SLUG;
            String newIdentity = extractTokenIdentity(cleanToken, cleanSlug);
            String prevIdentity = p.getString(KEY_ACCOUNT_IDENTITY, "");
            boolean identityChanged = prevIdentity.isEmpty() || !newIdentity.equals(prevIdentity);
            long prevLastId = p.getLong(KEY_LAST_EVENT_ID, 0L);
            long nextLastId = identityChanged
                ? Math.max(0L, lastEventId)
                : (prevLastId > 0L ? prevLastId : Math.max(0L, lastEventId));

            p.edit()
                .putBoolean(KEY_ENABLED, enabled)
                .putString(KEY_POLL_URL, pollUrl != null ? pollUrl.trim() : "")
                .putString(KEY_SCHOOL_SLUG, cleanSlug)
                .putString(KEY_POLL_TOKEN, cleanToken)
                .putString(KEY_ACCOUNT_IDENTITY, newIdentity)
                .putLong(KEY_LAST_EVENT_ID, nextLastId)
                .commit();
            return identityChanged;
        }
    }

    public static boolean markEventDeliveredIfNewer(Context context, long eventId) {
        synchronized (POLL_LOCK) {
            if (eventId <= 0L) return true;
            SharedPreferences p = prefs(context);
            long prev = p.getLong(KEY_LAST_EVENT_ID, 0L);
            if (eventId <= prev) {
                return false;
            }
            p.edit().putLong(KEY_LAST_EVENT_ID, eventId).commit();
            return true;
        }
    }

    public static void advanceLastEventId(Context context, long nextId) {
        synchronized (POLL_LOCK) {
            if (nextId <= 0L) return;
            SharedPreferences p = prefs(context);
            long prev = p.getLong(KEY_LAST_EVENT_ID, 0L);
            if (nextId > prev) {
                p.edit().putLong(KEY_LAST_EVENT_ID, nextId).commit();
            }
        }
    }

    public static void clearRegistration(Context context) {
        synchronized (POLL_LOCK) {
            prefs(context).edit()
                .putBoolean(KEY_ENABLED, false)
                .putBoolean(KEY_FCM_SERVER_ACTIVE, false)
                .remove(KEY_POLL_TOKEN)
                .remove(KEY_ACCOUNT_IDENTITY)
                .commit();
        }
        cancelBackgroundPolling(context);
    }

    public static void startPushService(Context context, boolean reconnect) {
        Context appCtx = context.getApplicationContext();
        if (!isEnabled(appCtx) || !hasNotificationPermission(appCtx)) return;
        ensureChannel(appCtx);
        try {
            Intent intent = new Intent(appCtx, NotificationPushService.class);
            intent.setAction(reconnect ? NotificationPushService.ACTION_RECONNECT : NotificationPushService.ACTION_START);
            ContextCompat.startForegroundService(appCtx, intent);
            setLastError("");
        } catch (Throwable err) {
            setLastError(err.getClass().getSimpleName() + ": " + (err.getMessage() != null ? err.getMessage() : ""));
            // Android 12-15 may restrict background FGS launches unless battery exemption is granted;
            // WorkManager & AlarmManager fallback remain active.
        }
    }

    public static void stopPushService(Context context) {
        Context appCtx = context.getApplicationContext();
        try {
            appCtx.stopService(new Intent(appCtx, NotificationPushService.class));
        } catch (Throwable ignored) {}
    }

    public static void scheduleBackgroundPolling(Context context) {
        scheduleBackgroundPolling(context, false);
    }

    public static void scheduleBackgroundPolling(Context context, boolean reconnectService) {
        Context appCtx = context.getApplicationContext();
        if (!isEnabled(appCtx) || !hasNotificationPermission(appCtx)) return;
        ensureChannel(appCtx);

        // When Firebase Cloud Messaging (FCM) is active on both device & server,
        // Google Play Services delivers high-priority closed-app push natively with
        // zero battery drain and zero persistent foreground service notification!
        if (isFcmModeActive(appCtx)) {
            stopPushService(appCtx);
            cancelWatchdogAlarm(appCtx);
            try {
                Constraints constraints = new Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build();
                PeriodicWorkRequest workReq = new PeriodicWorkRequest.Builder(
                    NotificationPollWorker.class,
                    60,
                    TimeUnit.MINUTES
                )
                    .setConstraints(constraints)
                    .build();
                WorkManager.getInstance(appCtx).enqueueUniquePeriodicWork(
                    WORK_NAME,
                    ExistingPeriodicWorkPolicy.UPDATE,
                    workReq
                );
            } catch (Throwable ignored) {}
            return;
        }

        // Fallback mode (non-GMS Huawei devices or before Firebase is configured):
        // 1. Real-time persistent WebSocket Foreground Service
        startPushService(appCtx, reconnectService);

        // 2. Unkillable OS periodic WorkManager safety net (every 15 min)
        try {
            Constraints constraints = new Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build();
            PeriodicWorkRequest workReq = new PeriodicWorkRequest.Builder(
                NotificationPollWorker.class,
                15,
                TimeUnit.MINUTES
            )
                .setConstraints(constraints)
                .build();
            WorkManager.getInstance(appCtx).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                workReq
            );
        } catch (Throwable ignored) {}

        // 3. AlarmManager watchdog to guarantee polling & service revival
        scheduleNextAlarm(appCtx);
    }

    public static void enqueueImmediateCatchupWork(Context context) {
        Context appCtx = context.getApplicationContext();
        if (!isEnabled(appCtx) || !hasNotificationPermission(appCtx)) return;
        try {
            Constraints constraints = new Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build();
            OneTimeWorkRequest req = new OneTimeWorkRequest.Builder(NotificationPollWorker.class)
                .setConstraints(constraints)
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build();
            WorkManager.getInstance(appCtx).enqueue(req);
        } catch (Throwable ignored) {}
    }

    public static void scheduleNextAlarm(Context context) {
        long delay = (NotificationPushService.isRunning() && NotificationPushService.isSocketConnected())
            ? ALARM_INTERVAL_CONNECTED_MS
            : ALARM_INTERVAL_FALLBACK_MS;
        scheduleWatchdogAlarm(context, delay);
    }

    public static void scheduleWatchdogAlarm(Context context, long delayMs) {
        Context appCtx = context.getApplicationContext();
        if (!isEnabled(appCtx) || !hasNotificationPermission(appCtx)) return;
        try {
            AlarmManager am = (AlarmManager) appCtx.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            PendingIntent pi = buildAlarmPendingIntent(appCtx);
            long triggerAt = SystemClock.elapsedRealtime() + Math.max(2_000L, delayMs);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (am.canScheduleExactAlarms()) {
                    am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi);
                } else {
                    am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi);
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi);
            } else {
                am.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi);
            }
        } catch (Throwable ignored) {}
    }

    public static void cancelWatchdogAlarm(Context context) {
        Context appCtx = context.getApplicationContext();
        try {
            AlarmManager am = (AlarmManager) appCtx.getSystemService(Context.ALARM_SERVICE);
            if (am != null) {
                am.cancel(buildAlarmPendingIntent(appCtx));
            }
        } catch (Throwable ignored) {}
    }

    public static void cancelBackgroundPolling(Context context) {
        Context appCtx = context.getApplicationContext();
        stopPushService(appCtx);
        try {
            WorkManager.getInstance(appCtx).cancelUniqueWork(WORK_NAME);
        } catch (Throwable ignored) {}
        cancelWatchdogAlarm(appCtx);
    }

    private static PendingIntent buildAlarmPendingIntent(Context appCtx) {
        Intent intent = new Intent(appCtx, NotificationAlarmReceiver.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        return PendingIntent.getBroadcast(appCtx, ALARM_REQUEST_CODE, intent, flags);
    }

    public static void showNotification(
        Context context,
        String title,
        String body,
        String targetUrl,
        String tag
    ) {
        Context appCtx = context.getApplicationContext();
        if (!hasNotificationPermission(appCtx)) return;
        ensureChannel(appCtx);

        PowerManager.WakeLock wakeLock = null;
        try {
            PowerManager pm = (PowerManager) appCtx.getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "alagha:notify_delivery");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire(3_000L);
            }
        } catch (Throwable ignored) {}

        try {
            String resolvedTitle = (title == null || title.trim().isEmpty())
                ? BuildConfig.SCHOOL_NAME
                : title.trim();
            String resolvedBody = (body == null || body.trim().isEmpty())
                ? "لديك إشعار جديد من " + BuildConfig.SCHOOL_NAME
                : body.trim();

            String fullUrl = BuildConfig.SCHOOL_URL;
            if (targetUrl != null && !targetUrl.trim().isEmpty()) {
                String trimmed = targetUrl.trim();
                if (trimmed.startsWith("https://") || trimmed.startsWith("http://")) {
                    fullUrl = trimmed;
                } else if (trimmed.startsWith("/")) {
                    fullUrl = "https://" + BuildConfig.SCHOOL_HOST + trimmed;
                } else {
                    fullUrl = "https://" + BuildConfig.SCHOOL_HOST + "/" + trimmed;
                }
            }

            Intent openIntent = new Intent(appCtx, MainActivity.class);
            openIntent.setAction(Intent.ACTION_VIEW);
            openIntent.setData(Uri.parse(fullUrl));
            openIntent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_NEW_TASK);

            int notifId = (tag != null && !tag.trim().isEmpty())
                ? (tag.trim().hashCode() & 0x7fffffff)
                : ((int) (System.currentTimeMillis() & 0x7fffffff));
            if (notifId == NotificationPushService.SERVICE_NOTIFICATION_ID) {
                notifId += 1;
            }

            int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                piFlags |= PendingIntent.FLAG_IMMUTABLE;
            }
            PendingIntent contentIntent = PendingIntent.getActivity(appCtx, notifId, openIntent, piFlags);

            int accentColor = Color.parseColor("#10896B");
            try {
                accentColor = Color.parseColor(BuildConfig.PRIMARY_HEX);
            } catch (Throwable ignored) {}

            NotificationCompat.Builder builder = new NotificationCompat.Builder(appCtx, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_notify)
                .setColor(accentColor)
                .setContentTitle(resolvedTitle)
                .setContentText(resolvedBody)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(resolvedBody))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setDefaults(NotificationCompat.DEFAULT_ALL)
                .setWhen(System.currentTimeMillis())
                .setShowWhen(true)
                .setAutoCancel(true)
                .setContentIntent(contentIntent);

            try {
                Bitmap largeIcon = BitmapFactory.decodeResource(appCtx.getResources(), R.drawable.school_splash_logo);
                if (largeIcon != null) {
                    builder.setLargeIcon(largeIcon);
                }
            } catch (Throwable ignored) {}

            try {
                NotificationManagerCompat.from(appCtx).notify(notifId, builder.build());
            } catch (SecurityException ignored) {}
        } finally {
            if (wakeLock != null && wakeLock.isHeld()) {
                try {
                    wakeLock.release();
                } catch (Throwable ignored) {}
            }
        }
    }

    public static void pollServerOnce(Context context) {
        Context appCtx = context.getApplicationContext();
        synchronized (POLL_LOCK) {
            if (!isEnabled(appCtx) || !hasNotificationPermission(appCtx)) return;
            SharedPreferences p = prefs(appCtx);
            String pollUrl = p.getString(KEY_POLL_URL, "");
            String pollToken = p.getString(KEY_POLL_TOKEN, "");
            String schoolSlug = p.getString(KEY_SCHOOL_SLUG, BuildConfig.SCHOOL_SLUG);
            long lastId = p.getLong(KEY_LAST_EVENT_ID, 0L);

            if (pollUrl.isEmpty() || pollToken.isEmpty()) return;

            HttpURLConnection conn = null;
            try {
                String sep = pollUrl.contains("?") ? "&" : "?";
                URL url = new URL(pollUrl + sep + "after=" + lastId);
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(6_000);
                conn.setReadTimeout(7_000);
                conn.setUseCaches(false);
                conn.setRequestProperty("Authorization", "Bearer " + pollToken);
                conn.setRequestProperty("X-School-Slug", schoolSlug);
                conn.setRequestProperty("Accept", "application/json");
                conn.setRequestProperty("User-Agent", "AlaghaNativeApp/3.0 (Android)");

                int status = conn.getResponseCode();
                if (status == 401) {
                    clearRegistration(appCtx);
                    return;
                }
                if (status < 200 || status >= 300) {
                    return;
                }

                InputStream is = conn.getInputStream();
                BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) {
                    sb.append(line);
                }
                reader.close();

                JSONObject json = new JSONObject(sb.toString());
                if (!json.optBoolean("ok", false)) return;

                long nextLastId = json.optLong("lastId", lastId);
                JSONArray items = json.optJSONArray("items");

                if (items != null) {
                    for (int i = 0; i < items.length(); i++) {
                        JSONObject item = items.optJSONObject(i);
                        if (item == null) continue;
                        long itemId = item.optLong("id", 0L);
                        if (itemId > 0L && itemId <= lastId) continue;
                        if (itemId > lastId) lastId = itemId;
                        String title = item.optString("title", BuildConfig.SCHOOL_NAME);
                        String body = item.optString("body", "");
                        String targetUrl = item.optString("url", BuildConfig.SCHOOL_URL);
                        String tag = item.optString("tag", "alagha-item-" + itemId);
                        showNotification(appCtx, title, body, targetUrl, tag);
                    }
                }

                long finalLastId = Math.max(lastId, nextLastId);
                if (finalLastId > p.getLong(KEY_LAST_EVENT_ID, 0L)) {
                    p.edit().putLong(KEY_LAST_EVENT_ID, finalLastId).commit();
                }
            } catch (Throwable ignored) {
                // ignore transient offline/network error
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        }
    }
}
