package net.wingfactor.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

import java.util.concurrent.CompletableFuture;

public final class CallMediaService extends Service {
    private static final String CHANNEL = "active_support_call";
    private static final int NOTIFICATION = 3401;
    private static volatile Session active;
    private Session running;

    record Session(boolean video, CompletableFuture<Boolean> started, Runnable hangup) {}

    static Session start(Context context, boolean video, Runnable hangup) {
        if (active != null) return null;
        Session session = new Session(video, new CompletableFuture<>(), hangup);
        active = session;
        try {
            context.startForegroundService(new Intent(context, CallMediaService.class));
            return session;
        } catch (IllegalStateException | SecurityException unavailable) {
            active = null;
            return null;
        }
    }

    static void stop(Context context, Session session) {
        if (session == null || active != session) return;
        active = null;
        session.started().complete(false);
        context.stopService(new Intent(context, CallMediaService.class));
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        running = active;
        if (running == null) {
            stopSelf(startId);
            return START_NOT_STICKY;
        }

        NotificationManager notifications = getSystemService(NotificationManager.class);
        notifications.createNotificationChannel(new NotificationChannel(CHANNEL, "Ongoing calls",
                NotificationManager.IMPORTANCE_LOW));
        Intent resume = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent show = PendingIntent.getActivity(this, NOTIFICATION, resume,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification notification = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(running.video() ? "WingFactor video call" : "WingFactor voice call")
                .setContentText("Tap to return to the call")
                .setCategory(Notification.CATEGORY_CALL)
                .setContentIntent(show)
                .setOngoing(true)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .build();
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                int types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
                if (running.video()) types |= ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA;
                startForeground(NOTIFICATION, notification, types);
            } else startForeground(NOTIFICATION, notification);
            running.started().complete(true);
        } catch (IllegalStateException | SecurityException denied) {
            running.started().complete(false);
            stopSelf(startId);
        }
        return START_NOT_STICKY;
    }

    @Override public void onDestroy() {
        if (running != null && active == running) {
            active = null;
            running.started().complete(false);
            running.hangup().run();
        }
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
