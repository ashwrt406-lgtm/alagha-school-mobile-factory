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
        PushNotificationHelper.pollServerOnce(appCtx);
        PushNotificationHelper.scheduleNextAlarm(appCtx);
        return Result.success();
    }
}
