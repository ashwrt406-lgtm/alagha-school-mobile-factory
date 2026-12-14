package iq.edu.alagha.schoolapp;

import android.content.Context;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.PowerManager;

import androidx.annotation.NonNull;
import androidx.work.ForegroundInfo;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

public class NotificationPollWorker extends Worker {

    public NotificationPollWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    @NonNull
    @Override
    public ForegroundInfo getForegroundInfo() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return new ForegroundInfo(
                NotificationPushService.SERVICE_NOTIFICATION_ID,
                PushNotificationHelper.buildServiceNotification(getApplicationContext()),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
            );
        }
        return new ForegroundInfo(
            NotificationPushService.SERVICE_NOTIFICATION_ID,
            PushNotificationHelper.buildServiceNotification(getApplicationContext())
        );
    }

    @NonNull
    @Override
    public Result doWork() {
        Context appCtx = getApplicationContext();
        if (!PushNotificationHelper.isEnabled(appCtx) || !PushNotificationHelper.hasNotificationPermission(appCtx)) {
            return Result.success();
        }
        if (PushNotificationHelper.isFcmModeActive(appCtx)) {
            // FCM delivers pushes at the OS level; just keep token synced without starting a foreground service
            PushNotificationHelper.syncFcmTokenToServer(appCtx, PushNotificationHelper.getFcmToken(appCtx));
            return Result.success();
        }
        PowerManager.WakeLock wakeLock = null;
        try {
            PowerManager pm = (PowerManager) appCtx.getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "alagha:push_worker");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire(12_000L);
            }
            if (!NotificationPushService.isRunning()) {
                PushNotificationHelper.startPushService(appCtx, false);
            } else {
                NotificationPushService.triggerKeepaliveFromAlarm(appCtx);
            }
            PushNotificationHelper.pollServerOnce(appCtx);
            PushNotificationHelper.scheduleNextAlarm(appCtx);
        } finally {
            if (wakeLock != null && wakeLock.isHeld()) {
                try {
                    wakeLock.release();
                } catch (Throwable ignored) {}
            }
        }
        return Result.success();
    }
}
