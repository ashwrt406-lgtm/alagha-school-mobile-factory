package iq.edu.alagha.schoolapp;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

public class NotificationPollWorker extends Worker {

    public NotificationPollWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    @NonNull
    @Override
    public Result doWork() {
        Context appCtx = getApplicationContext();
        if (!PushNotificationHelper.isEnabled(appCtx) || !PushNotificationHelper.hasNotificationPermission(appCtx)) {
            return Result.success();
        }
        if (!NotificationPushService.isRunning()) {
            PushNotificationHelper.startPushService(appCtx, false);
        }
        PushNotificationHelper.pollServerOnce(appCtx);
        PushNotificationHelper.scheduleNextAlarm(appCtx);
        return Result.success();
    }
}
