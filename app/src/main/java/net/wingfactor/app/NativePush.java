package net.wingfactor.app;

import android.app.NotificationManager;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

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
    private static final String REGISTERED_BINDING = "push.registeredBinding";
    private static final ExecutorService network = Executors.newSingleThreadExecutor();
    private static final Handler main = new Handler(Looper.getMainLooper());
    private static volatile String visibleRoom;
    private static String registeredBinding = "";
    private static String registeredToken = "";
    private static long registeredAt;

    private NativePush() {}

    static void visible(String room) { visibleRoom = room; }

    static boolean viewing(String room) {
        return room != null && !room.isEmpty() && room.equals(visibleRoom);
    }

    static boolean configured(Context context) { return !FirebaseApp.getApps(context).isEmpty(); }

    static boolean allowed(Context context) {
        return context.getSystemService(NotificationManager.class).areNotificationsEnabled();
    }

    static boolean registered(SessionVault vault) { return accepts(vault, vault.get(BINDING)); }

    static boolean accepts(SessionVault vault, String binding) {
        if (binding == null || binding.isEmpty() || !binding.equals(vault.get(BINDING))) return false;
        String registered = vault.get(REGISTERED_BINDING);
        // Installations upgrading from the earlier signed-in build keep their registration.
        return binding.equals(registered) || (registered.isEmpty() && "true".equals(vault.get(ENABLED)));
    }

    static void activate(MainActivity app, String lane, String actor) {
        SessionVault vault = app.vault;
        try {
            if (!lane.equals(vault.get(ACTIVE_LANE)) || !actor.equals(vault.get(ACTOR))
                    || vault.get(BINDING).isEmpty()) {
                vault.put(REGISTERED_BINDING, "pending");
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
        if (configured(app) && allowed(app) && "true".equals(app.vault.get(ENABLED))) {
            request(app, lane, false, false, () -> {}, error -> {});
        }
    }

    static void register(MainActivity app, String lane, Runnable done, Consumer<Exception> failed) {
        request(app, lane, true, false, done, failed);
    }

    static void test(MainActivity app, String lane, Runnable done, Consumer<Exception> failed) {
        request(app, lane, false, true, done, failed);
    }

    private static void request(MainActivity app, String lane, boolean enable, boolean test,
                                Runnable done, Consumer<Exception> failed) {
        if (!configured(app)) {
            failed.accept(new IOException("This build has no Firebase notification configuration."));
            return;
        }
        if (!allowed(app)) {
            failed.accept(new IOException("Allow WingFactor notifications in Android settings."));
            return;
        }
        Context context = app.getApplicationContext();
        SessionVault vault = app.vault;
        String binding = vault.get(BINDING);
        if (lane == null || binding.isEmpty() || !lane.equals(vault.get(ACTIVE_LANE))) return;
        FirebaseMessaging messaging = FirebaseMessaging.getInstance();
        messaging.getToken().addOnCompleteListener(task -> {
            if (!binding.equals(vault.get(BINDING))) return;
            if (!task.isSuccessful() || task.getResult() == null) {
                failed.accept(new IOException("Could not register this device with Firebase. Try again."));
                return;
            }
            update(context, vault, lane, binding, task.getResult(), enable, test, done, failed);
        });
    }

    static void rotated(Context context, String token) {
        SessionVault vault = new SessionVault(context);
        String lane = vault.get(ACTIVE_LANE);
        String binding = vault.get(BINDING);
        if ("true".equals(vault.get(ENABLED)) && !lane.isEmpty() && !binding.isEmpty()) {
            update(context, vault, lane, binding, token, false, false, () -> {}, error -> {});
        }
    }

    private static void update(Context context, SessionVault vault, String lane, String binding, String token,
                               boolean enable, boolean test, Runnable done, Consumer<Exception> failed) {
        network.execute(() -> {
            if (!current(vault, lane, binding) || !allowed(context)) return;
            try {
                Api api = new Api(vault);
                var device = Json.of("token", token, "binding", binding);
                long now = SystemClock.elapsedRealtime();
                if (enable || !binding.equals(registeredBinding) || !token.equals(registeredToken)
                        || now - registeredAt > 15 * 60_000L) {
                    api.post(Api.SUPPORT + "native-push", lane, device);
                    if (!current(vault, lane, binding)) return;
                    vault.put(REGISTERED_BINDING, binding);
                    vault.put(ENABLED, "true");
                    registeredBinding = binding;
                    registeredToken = token;
                    registeredAt = now;
                    FirebaseMessaging.getInstance().setAutoInitEnabled(true);
                    SupportMessagingService.createChannels(context.getSystemService(NotificationManager.class));
                }
                if (test && current(vault, lane, binding)) {
                    api.post(Api.SUPPORT + "native-push/test", lane, device);
                }
                main.post(() -> { if (current(vault, lane, binding)) done.run(); });
            } catch (Exception error) {
                main.post(() -> {
                    if (!current(vault, lane, binding)) return;
                    if (error instanceof Api.Failure failure && (failure.status == 404 || failure.status == 503)) {
                        failed.accept(new IOException(test ? "The Android test alert endpoint is unavailable."
                                : "The support server has not been configured to send Android notifications."));
                    } else failed.accept(error);
                });
            }
        });
    }

    private static boolean current(SessionVault vault, String lane, String binding) {
        return binding.equals(vault.get(BINDING)) && lane.equals(vault.get(ACTIVE_LANE));
    }
}
