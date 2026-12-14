package iq.edu.alagha.schoolapp;

import android.content.Context;

import androidx.annotation.NonNull;

import com.google.firebase.messaging.FirebaseMessagingService;
import com.google.firebase.messaging.RemoteMessage;

import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Receives OS-level high-priority Firebase Cloud Messaging (FCM) notifications
 * from Google Play Services even when the app is completely closed, swiped away
 * from Recents, or the device is in deep Doze mode.
 */
public class AlaghaFirebaseMessagingService extends FirebaseMessagingService {

    private static final ExecutorService TOKEN_EXECUTOR = Executors.newSingleThreadExecutor();

    @Override
    public void onNewToken(@NonNull String token) {
        super.onNewToken(token);
        Context appCtx = getApplicationContext();
        PushNotificationHelper.saveFcmToken(appCtx, token);
        MainActivity.notifyFcmTokenUpdated();

        if (PushNotificationHelper.isEnabled(appCtx)) {
            TOKEN_EXECUTOR.execute(() -> PushNotificationHelper.syncFcmTokenToServer(appCtx, token));
        }
    }

    @Override
    public void onMessageReceived(@NonNull RemoteMessage remoteMessage) {
        super.onMessageReceived(remoteMessage);
        Context appCtx = getApplicationContext();
        PushNotificationHelper.ensureChannel(appCtx);

        Map<String, String> data = remoteMessage.getData();
        RemoteMessage.Notification notif = remoteMessage.getNotification();

        String title = data.get("title");
        if ((title == null || title.trim().isEmpty()) && notif != null) {
            title = notif.getTitle();
        }
        if (title == null || title.trim().isEmpty()) {
            title = BuildConfig.SCHOOL_NAME;
        }

        String body = data.get("body");
        if ((body == null || body.trim().isEmpty()) && notif != null) {
            body = notif.getBody();
        }
        if (body == null || body.trim().isEmpty()) {
            body = "لديك إشعار جديد من " + BuildConfig.SCHOOL_NAME;
        }

        String url = data.get("url");
        if (url == null || url.trim().isEmpty()) {
            url = BuildConfig.SCHOOL_URL;
        }

        String tag = data.get("tag");
        long eventId = 0L;
        String rawEventId = data.get("event_id");
        if (rawEventId != null && !rawEventId.trim().isEmpty()) {
            try {
                eventId = Long.parseLong(rawEventId.trim());
            } catch (Throwable ignored) {
                eventId = 0L;
            }
        }

        if (eventId > 0L && !PushNotificationHelper.markEventDeliveredIfNewer(appCtx, eventId)) {
            return;
        }
        if (tag == null || tag.trim().isEmpty()) {
            tag = eventId > 0L ? ("alagha-item-" + eventId) : ("alagha-fcm-" + System.currentTimeMillis());
        }

        PushNotificationHelper.showNotification(appCtx, title, body, url, tag);
    }
}
