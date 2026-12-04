package net.wingfactor.app;

import android.app.NotificationManager;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import com.google.firebase.FirebaseApp;
import com.google.firebase.messaging.FirebaseMessaging;

import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

final class NativePush {
    static final String OPEN = "net.wingfactor.app.OPEN_NOTIFICATION";
    static final String ROOM = "room";
    static final String BINDING = "push.binding";
    static final String ACTIVE_LANE = "push.lane";
    private static final String ACTOR = "push.actor";
    private static final String ENABLED = "push.enabled";
    private static final ExecutorService network = Executors.newSingleThreadExecutor();
    private static volatile String visibleRoom;

    private NativePush() {}

    static void visible(String room) { visibleRoom = room; }

    static boolean viewing(String room) {
        return room != null && !room.isEmpty() && room.equals(visibleRoom);
    }

    static void activate(MainActivity app, String lane, String actor) {
        SessionVault vault = app.vault;
        try {
            if (!lane.equals(vault.get(ACTIVE_LANE)) || !actor.equals(vault.get(ACTOR))
                    || vault.get(BINDING).isEmpty()) {
                vault.put(BINDING, UUID.randomUUID().toString());
                vault.put(ACTOR, actor);
                app.getSystemService(NotificationManager.class).cancelAll();
            }
            vault.put(ACTIVE_LANE, lane);
            sync(app, lane);
        } catch (java.security.GeneralSecurityException error) {
            app.notice("Unable to store this device's notification settings.");
        }
    }

    static void clear(MainActivity app, String lane) {
        if (lane == null || !lane.equals(app.vault.get(ACTIVE_LANE))) return;
        app.vault.remove(BINDING);
        app.vault.remove(ACTIVE_LANE);
        app.vault.remove(ACTOR);
        app.getSystemService(NotificationManager.class).cancelAll();
    }

    static void sync(MainActivity app, String lane) {
        if ("true".equals(app.vault.get(ENABLED))) register(app, lane, () -> {}, error -> {});
    }

    static void register(MainActivity app, String lane, Runnable done, Consumer<Exception> failed) {
        if (FirebaseApp.getApps(app).isEmpty()) {
            failed.accept(new IOException("Push notifications are unavailable in this build."));
            return;
        }
        if (lane == null || !app.getSystemService(NotificationManager.class).areNotificationsEnabled()) {
            failed.accept(new IOException("Allow WingFactor notifications in Android settings."));
            return;
        }
        Context context = app.getApplicationContext();
        FirebaseMessaging.getInstance().getToken().addOnCompleteListener(task -> {
            if (!task.isSuccessful()) {
                failed.accept(new IOException("Could not register notifications. Try again."));
                return;
            }
            update(context, new SessionVault(context), lane, task.getResult(), done, failed);
        });
    }

    static void rotated(Context context, String token) {
        SessionVault vault = new SessionVault(context);
        if ("true".equals(vault.get(ENABLED))) {
            update(context, vault, vault.get(ACTIVE_LANE), token, () -> {}, error -> {});
        }
    }

    private static void update(Context context, SessionVault vault, String lane, String token,
                               Runnable done, Consumer<Exception> failed) {
        String binding = vault.get(BINDING);
        if (lane == null || binding.isEmpty() || !lane.equals(vault.get(ACTIVE_LANE))) return;
        Handler main = new Handler(Looper.getMainLooper());
        network.execute(() -> {
            if (!binding.equals(vault.get(BINDING))
                    || !context.getSystemService(NotificationManager.class).areNotificationsEnabled()) return;
            try {
                new Api(vault).post(Api.SUPPORT + "native-push", lane, Json.of("token", token, "binding", binding));
                if (binding.equals(vault.get(BINDING))) {
                    vault.put(ENABLED, "true");
                    main.post(() -> {
                        FirebaseMessaging.getInstance().setAutoInitEnabled(true);
                        done.run();
                    });
                }
            } catch (Exception error) {
                if (binding.equals(vault.get(BINDING))) main.post(() -> failed.accept(error));
            }
        });
    }
}
