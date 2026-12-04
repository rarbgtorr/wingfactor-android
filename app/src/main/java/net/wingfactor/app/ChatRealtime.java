package net.wingfactor.app;

import android.os.Handler;

import org.json.JSONObject;

import java.net.URI;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

import static net.wingfactor.app.Json.of;

final class ChatRealtime {
    private static final OkHttpClient CLIENT = new OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build();

    private final Handler handler;
    private final Runnable changed;
    private final Consumer<JSONObject> typing;
    private final Runnable heartbeat = this::sendHeartbeat;
    private WebSocket socket;
    private long lastFrame;
    private int reference;

    ChatRealtime(Handler handler, Runnable changed, Consumer<JSONObject> typing) {
        this.handler = handler;
        this.changed = changed;
        this.typing = typing;
    }

    void connect(JSONObject config) {
        stop();
        if (config == null) return;
        try {
            URI origin = URI.create(config.getString("url"));
            String key = config.getString("key");
            String id = config.getString("topic");
            String host = origin.getHost();
            if (!"https".equals(origin.getScheme()) || origin.getUserInfo() != null || origin.getPort() != -1
                    || host == null || !host.matches("[a-z0-9]{20}\\.supabase\\.co")
                    || !id.matches("wc-[A-Za-z0-9_-]{10,150}") || !key.matches("[A-Za-z0-9_.-]{10,2048}")) return;
            String topic = "realtime:" + id;
            String address = "wss://" + host + "/realtime/v1/websocket?apikey=" + Api.encode(key) + "&vsn=1.0.0";
            JSONObject options = of("broadcast", of("ack", false, "self", false), "presence", of("key", ""),
                    "postgres_changes", new org.json.JSONArray(), "private", false);
            socket = CLIENT.newWebSocket(new Request.Builder().url(address).build(), new WebSocketListener() {
                @Override public void onOpen(WebSocket connection, Response response) {
                    handler.post(() -> {
                        if (socket != connection) return;
                        lastFrame = android.os.SystemClock.elapsedRealtime();
                        send(topic, "phx_join", of("config", options, "access_token", key));
                        handler.postDelayed(heartbeat, 25_000);
                    });
                }

                @Override public void onMessage(WebSocket connection, String raw) {
                    if (raw.length() > 32_768) return;
                    handler.post(() -> {
                        if (socket != connection) return;
                        lastFrame = android.os.SystemClock.elapsedRealtime();
                        try {
                            JSONObject frame = new JSONObject(raw);
                            if (!topic.equals(frame.optString("topic"))) return;
                            JSONObject wrapper = frame.optJSONObject("payload");
                            if (wrapper == null) return;
                            String event = frame.optString("event");
                            if (event.equals("phx_reply") && wrapper.optString("status").equals("ok")) changed.run();
                            if (!event.equals("broadcast")) return;
                            if (wrapper.optString("event").equals("change")) changed.run();
                            JSONObject details = wrapper.optJSONObject("payload");
                            if (wrapper.optString("event").equals("typing") && details != null) typing.accept(details);
                        } catch (org.json.JSONException ignored) {
                            // Ignore invalid realtime messages. HTTP refresh remains available.
                        }
                    });
                }

                @Override public void onFailure(WebSocket connection, Throwable failure, Response response) {
                    handler.post(() -> { if (socket == connection) stop(); });
                }

                @Override public void onClosing(WebSocket connection, int code, String reason) {
                    handler.post(() -> { if (socket == connection) stop(); });
                }
            });
        } catch (Exception invalidConfig) {
            // HTTP refresh is always enabled.
        }
    }

    boolean connected() { return socket != null; }

    private void sendHeartbeat() {
        if (socket == null) return;
        if (android.os.SystemClock.elapsedRealtime() - lastFrame > 65_000) {
            stop();
            return;
        }
        send("phoenix", "heartbeat", of());
        handler.postDelayed(heartbeat, 25_000);
    }

    private void send(String topic, String event, JSONObject payload) {
        if (socket != null) socket.send(of("topic", topic, "event", event,
                "payload", payload, "ref", Integer.toString(++reference)).toString());
    }

    void stop() {
        handler.removeCallbacks(heartbeat);
        if (socket != null) socket.cancel();
        socket = null;
    }
}
