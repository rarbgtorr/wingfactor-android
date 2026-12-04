package net.wingfactor.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.RingtoneManager;
import android.net.Uri;

import com.google.firebase.messaging.FirebaseMessagingService;
import com.google.firebase.messaging.RemoteMessage;

import java.util.Map;

public final class SupportMessagingService extends FirebaseMessagingService {
    private static final String MESSAGES = "support_messages";
    private static final String CALLS = "support_calls";

    @Override public void onNewToken(String token) {
        NativePush.rotated(getApplicationContext(), token);
    }

    @Override public void onMessageReceived(RemoteMessage message) {
        Map<String, String> data = message.getData();
        SessionVault vault = new SessionVault(this);
        String binding = data.get(NativePush.BINDING);
        if (!NativePush.accepts(vault, binding)) return;
        String kind = data.getOrDefault("kind", "");
        String room = data.getOrDefault(NativePush.ROOM, "");
        boolean test = "test".equals(kind);
        if (!test && !room.matches("[A-Za-z0-9_-]{10,100}")) return;
        boolean call = "call".equals(kind);
        if (!call && !test && NativePush.viewing(room)) return;

        long expires;
        try {
            expires = Long.parseLong(data.getOrDefault("expiresAt", ""));
        } catch (NumberFormatException invalid) {
            return;
        }
        long remaining = expires - System.currentTimeMillis();
        if (remaining <= 0) return;

        NotificationManager manager = getSystemService(NotificationManager.class);
        if (!manager.areNotificationsEnabled()) return;
        createChannels(manager);
        String title = switch (kind) {
            case "test" -> "WingFactor notifications are working";
            case "call" -> "Incoming WingFactor call";
            case "assigned" -> "Conversation assigned";
            case "reminder", "escalation" -> "Support conversation needs a reply";
            default -> "New WingFactor message";
        };
        String tag = test ? "test" : (call ? "call:" : "room:") + room;
        Intent open = new Intent(this, MainActivity.class)
                .setAction(NativePush.OPEN)
                .setData(Uri.fromParts("wingfactor-notification", tag, null))
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(NativePush.BINDING, binding)
                .putExtra(NativePush.ROOM, room);
        PendingIntent tap = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder alert = new Notification.Builder(this, call ? CALLS : MESSAGES)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title)
                .setContentText(test ? "This device can receive support alerts."
                        : call ? "Tap to view the call" : "Open WingFactor to view the conversation")
                .setContentIntent(tap)
                .setAutoCancel(true)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setCategory(call ? Notification.CATEGORY_CALL : Notification.CATEGORY_MESSAGE);
        if (call) alert.setTimeoutAfter(remaining);
        if (NativePush.accepts(vault, binding)) manager.notify(tag, 1, alert.build());
    }

    static void createChannels(NotificationManager manager) {
        manager.createNotificationChannel(new NotificationChannel(MESSAGES, "Support chat",
                NotificationManager.IMPORTANCE_DEFAULT));
        NotificationChannel calls = new NotificationChannel(CALLS, "Incoming calls", NotificationManager.IMPORTANCE_HIGH);
        calls.setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
                new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build());
        calls.enableVibration(true);
        manager.createNotificationChannel(calls);
    }
}
