package iq.edu.alagha.schoolapp;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class NotificationAlarmReceiver extends BroadcastReceiver {

    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor();

    @Override
    public void onReceive(Context context, Intent intent) {
        Context appCtx = context.getApplicationContext();
        if (!PushNotificationHelper.isEnabled(appCtx)) {
            return;
        }
        final PendingResult pendingResult = goAsync();
        EXECUTOR.execute(() -> {
            try {
                PushNotificationHelper.pollServerOnce(appCtx);
                PushNotificationHelper.scheduleNextAlarm(appCtx);
            } finally {
                pendingResult.finish();
            }
        });
    }
}
