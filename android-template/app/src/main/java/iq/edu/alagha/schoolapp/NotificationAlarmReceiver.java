package iq.edu.alagha.schoolapp;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.PowerManager;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class NotificationAlarmReceiver extends BroadcastReceiver {

    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor();

    @Override
    public void onReceive(Context context, Intent intent) {
        Context appCtx = context.getApplicationContext();
        if (!PushNotificationHelper.isEnabled(appCtx) || !PushNotificationHelper.hasNotificationPermission(appCtx)) {
            return;
        }
        if (PushNotificationHelper.isFcmModeActive(appCtx)) {
            PushNotificationHelper.cancelWatchdogAlarm(appCtx);
            return;
        }
        final PendingResult pendingResult = goAsync();
        EXECUTOR.execute(() -> {
            PowerManager.WakeLock wakeLock = null;
            try {
                PowerManager pm = (PowerManager) appCtx.getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "alagha:push_alarm");
                    wakeLock.setReferenceCounted(false);
                    wakeLock.acquire(12_000L);
                }
                if (!NotificationPushService.isRunning()) {
                    PushNotificationHelper.startPushService(appCtx, false);
                } else {
                    NotificationPushService.triggerKeepaliveFromAlarm(appCtx);
                }
                if (!NotificationPushService.isSocketConnected()) {
                    PushNotificationHelper.pollServerOnce(appCtx);
                }
            } catch (Throwable ignored) {
                // keep alarm chain resilient
            } finally {
                // Always reschedule inside finally so transient failures never break the alarm chain
                PushNotificationHelper.scheduleNextAlarm(appCtx);
                if (wakeLock != null && wakeLock.isHeld()) {
                    try {
                        wakeLock.release();
                    } catch (Throwable ignored) {}
                }
                pendingResult.finish();
            }
        });
    }
}
