package iq.edu.alagha.schoolapp;

import android.Manifest;
import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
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
import android.os.SystemClock;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;
import androidx.work.Constraints;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

public final class PushNotificationHelper {

    private static final String PREFS_NAME = "alagha_native_push_v1";
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_POLL_URL = "poll_url";
    private static final String KEY_SCHOOL_SLUG = "school_slug";
    private static final String KEY_POLL_TOKEN = "poll_token";
    private static final String KEY_LAST_EVENT_ID = "last_event_id";
    private static final String KEY_DEVICE_ID = "device_id";

    public static final String CHANNEL_ID = "alagha_school_alerts_v1";
    private static final String WORK_NAME = "alagha_school_push_poll_work";
    private static final int ALARM_REQUEST_CODE = 77101;
    private static final long ALARM_INTERVAL_MS = 60_000L;

    private static final Object POLL_LOCK = new Object();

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
        p.edit().putString(KEY_DEVICE_ID, created).apply();
        return created;
    }

    public static boolean isEnabled(Context context) {
        SharedPreferences p = prefs(context);
        return p.getBoolean(KEY_ENABLED, false)
            && !p.getString(KEY_POLL_TOKEN, "").isEmpty()
            && !p.getString(KEY_POLL_URL, "").isEmpty();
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

    public static void ensureChannel(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        Context appCtx = context.getApplicationContext();
        NotificationManager nm = (NotificationManager) appCtx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return;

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

    public static void saveRegistration(
        Context context,
        String pollUrl,
        String schoolSlug,
        String pollToken,
        long lastEventId,
        boolean enabled
    ) {
        SharedPreferences p = prefs(context);
        String prevToken = p.getString(KEY_POLL_TOKEN, "");
        long prevLastId = p.getLong(KEY_LAST_EVENT_ID, 0L);
        long nextLastId = pollToken != null && pollToken.equals(prevToken)
            ? Math.max(prevLastId, lastEventId)
            : Math.max(0L, lastEventId);

        p.edit()
            .putBoolean(KEY_ENABLED, enabled)
            .putString(KEY_POLL_URL, pollUrl != null ? pollUrl.trim() : "")
            .putString(KEY_SCHOOL_SLUG, schoolSlug != null ? schoolSlug.trim() : BuildConfig.SCHOOL_SLUG)
            .putString(KEY_POLL_TOKEN, pollToken != null ? pollToken.trim() : "")
            .putLong(KEY_LAST_EVENT_ID, nextLastId)
            .apply();
    }

    public static void clearRegistration(Context context) {
        prefs(context).edit()
            .putBoolean(KEY_ENABLED, false)
            .remove(KEY_POLL_TOKEN)
            .apply();
        cancelBackgroundPolling(context);
    }

    public static void scheduleBackgroundPolling(Context context) {
        Context appCtx = context.getApplicationContext();
        if (!isEnabled(appCtx) || !hasNotificationPermission(appCtx)) return;
        ensureChannel(appCtx);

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

        scheduleNextAlarm(appCtx);
    }

    public static void scheduleNextAlarm(Context context) {
        Context appCtx = context.getApplicationContext();
        if (!isEnabled(appCtx) || !hasNotificationPermission(appCtx)) return;
        try {
            AlarmManager am = (AlarmManager) appCtx.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            PendingIntent pi = buildAlarmPendingIntent(appCtx);
            long triggerAt = SystemClock.elapsedRealtime() + ALARM_INTERVAL_MS;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi);
            } else {
                am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi);
            }
        } catch (Throwable ignored) {}
    }

    public static void cancelBackgroundPolling(Context context) {
        Context appCtx = context.getApplicationContext();
        try {
            WorkManager.getInstance(appCtx).cancelUniqueWork(WORK_NAME);
        } catch (Throwable ignored) {}
        try {
            AlarmManager am = (AlarmManager) appCtx.getSystemService(Context.ALARM_SERVICE);
            if (am != null) {
                am.cancel(buildAlarmPendingIntent(appCtx));
            }
        } catch (Throwable ignored) {}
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
                conn.setConnectTimeout(10_000);
                conn.setReadTimeout(12_000);
                conn.setUseCaches(false);
                conn.setRequestProperty("Authorization", "Bearer " + pollToken);
                conn.setRequestProperty("X-School-Slug", schoolSlug);
                conn.setRequestProperty("Accept", "application/json");
                conn.setRequestProperty("User-Agent", "AlaghaNativeApp/2.0 (Android)");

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
                if (nextLastId > lastId) {
                    p.edit().putLong(KEY_LAST_EVENT_ID, nextLastId).apply();
                }

                if (items != null) {
                    for (int i = 0; i < items.length(); i++) {
                        JSONObject item = items.optJSONObject(i);
                        if (item == null) continue;
                        long itemId = item.optLong("id", 0L);
                        String title = item.optString("title", BuildConfig.SCHOOL_NAME);
                        String body = item.optString("body", "");
                        String targetUrl = item.optString("url", BuildConfig.SCHOOL_URL);
                        String tag = item.optString("tag", "alagha-item-" + itemId);
                        showNotification(appCtx, title, body, targetUrl, tag);
                    }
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
