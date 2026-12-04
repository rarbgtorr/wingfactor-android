package net.wingfactor.app;

import android.app.Dialog;
import android.media.AudioManager;
import android.media.Ringtone;
import android.media.RingtoneManager;
import android.view.View;
import android.view.Window;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;
import org.webrtc.AudioSource;
import org.webrtc.AudioTrack;
import org.webrtc.Camera2Enumerator;
import org.webrtc.CameraVideoCapturer;
import org.webrtc.DataChannel;
import org.webrtc.DefaultVideoDecoderFactory;
import org.webrtc.DefaultVideoEncoderFactory;
import org.webrtc.EglBase;
import org.webrtc.IceCandidate;
import org.webrtc.MediaConstraints;
import org.webrtc.MediaStream;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.RtpTransceiver;
import org.webrtc.SdpObserver;
import org.webrtc.SessionDescription;
import org.webrtc.SurfaceTextureHelper;
import org.webrtc.SurfaceViewRenderer;
import org.webrtc.VideoSource;
import org.webrtc.VideoTrack;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static net.wingfactor.app.Json.of;
import static net.wingfactor.app.Json.rows;

final class RtcCalls {
    private static final String ENDPOINT = Api.SUPPORT + "calls";
    private static final long TIMEOUT = 45_000;
    private static boolean initialized;
    private final MainActivity app;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    private String lane;
    private JSONObject config;
    private JSONObject call;
    private long after;
    private long lastSuccess;
    private boolean ready;
    private boolean remoteDescription;
    private final List<IceCandidate> remoteIce = new ArrayList<>();
    private final List<IceCandidate> localIce = new ArrayList<>();
    private PeerConnection peer;
    private PeerConnectionFactory factory;
    private EglBase egl;
    private AudioSource audioSource;
    private VideoSource videoSource;
    private AudioTrack audioTrack;
    private VideoTrack videoTrack;
    private SurfaceTextureHelper captureThread;
    private CameraVideoCapturer camera;
    private AudioManager audio;
    private int audioMode;
    private boolean speaker;
    private Dialog dialog;
    private TextView status;
    private Button mute;
    private Button toggleCamera;
    private Button answer;
    private Button end;
    private SurfaceViewRenderer localVideo;
    private SurfaceViewRenderer remoteVideo;
    private VideoTrack attachedLocal;
    private VideoTrack attachedRemote;
    private String renderedId = "";
    private Ringtone ringtone;
    private final Runnable ringAgain = this::playRing;
    private volatile String displayId = "";
    private volatile boolean connected;
    private volatile CallMediaService.Session mediaService;
    private volatile boolean allowedInForeground = true;

    RtcCalls(MainActivity app) {
        this.app = app;
        worker.scheduleWithFixedDelay(this::tick, 1, 2, TimeUnit.SECONDS);
    }

    void session(String session, JSONObject settings) {
        worker.execute(() -> {
            if (!session.equals(lane)) finish(true);
            lane = session;
            config = settings;
        });
    }

    boolean active() { return !displayId.isEmpty(); }

    void start(String room, boolean video) {
        if (active()) { app.notice("Finish the current call first."); return; }
        app.mediaPermission(video, () -> withCallMedia(video, () -> startCall(room, video)),
                () -> app.notice(video ? "Allow the microphone and camera to place a video call."
                        : "Allow the microphone to place a voice call."));
    }

    void foreground(boolean active) {
        allowedInForeground = active;
        if (!active) stopRing();
        else worker.execute(this::render);
    }

    private void withCallMedia(boolean video, Runnable start) {
        if (mediaService != null) return;
        CallMediaService.Session service = CallMediaService.start(app, video,
                () -> { if (!worker.isShutdown()) worker.execute(() -> finish(true)); });
        if (service == null) {
            app.notice("Android could not start call audio.");
            return;
        }
        mediaService = service;
        worker.execute(() -> {
            try {
                if (!service.started().get(5, TimeUnit.SECONDS)) throw new IOException("Call media is unavailable.");
                start.run();
                if (!ready && mediaService == service) stopCallMedia();
            } catch (Exception error) {
                fail(error);
            }
        });
    }

    private void stopCallMedia() {
        CallMediaService.Session service = mediaService;
        mediaService = null;
        app.handler.post(() -> CallMediaService.stop(app, service));
    }

    void signedOut() {
        worker.execute(() -> {
            finish(true);
            lane = null;
            config = null;
        });
    }

    void close() {
        worker.execute(() -> {
            finish(true);
            if (factory != null) factory.dispose();
            if (egl != null) app.handler.post(() -> egl.release());
        });
        worker.shutdown();
    }

    private void startCall(String room, boolean video) {
        if (call != null || lane == null || config == null || mediaService == null) return;
        String kind = video ? "video" : "voice";
        call = of("id", UUID.randomUUID().toString(), "roomId", room, "status", "preparing", "media", kind);
        lastSuccess = System.currentTimeMillis();
        render();
        try {
            prepare(video);
            SessionDescription offer = makeDescription(true);
            setDescription(offer, true);
            JSONObject result = action("start", of("type", "offer", "sdp", offer.description, "media", kind));
            ready = true;
            consume(result);
            flushIce();
        } catch (Exception failure) {
            fail(failure);
        }
    }

    private void accept(String id) {
        if (call == null || !call.optString("id").equals(id) || ready || mediaService == null) return;
        try {
            prepare(call.optString("media").equals("video"));
            JSONObject accepted = action("accept", of());
            ready = true;
            consume(accepted);
            if (!remoteDescription || peer == null) throw new IOException("The call offer is no longer available.");
            SessionDescription answer = makeDescription(false);
            setDescription(answer, true);
            action("signal", of("kind", "answer", "data", of("type", "answer", "sdp", answer.description)));
            flushIce();
        } catch (Exception failure) {
            fail(failure);
        }
    }

    private void tick() {
        if (lane == null || config == null || (!allowedInForeground && !ready)) return;
        try {
            if (call != null && ready) {
                consume(action("poll", of()));
                flushIce();
            } else {
                JSONArray list = app.api.array(ENDPOINT, lane);
                JSONObject incoming = rows(list).stream().filter(item -> item.optBoolean("incoming")
                        && item.optString("status").equals("ringing")).findFirst().orElse(null);
                if (incoming != null) {
                    call = incoming;
                    render();
                } else if (call != null) finish(false);
            }
            lastSuccess = System.currentTimeMillis();
        } catch (Exception failure) {
            if (call != null && (System.currentTimeMillis() - lastSuccess > TIMEOUT
                    || failure instanceof Api.Failure http && (http.status == 401 || http.status == 403))) fail(failure);
        }
    }

    private JSONObject action(String action, JSONObject payload) throws Exception {
        if (call == null || lane == null) throw new IOException("The call has ended.");
        return app.api.post(ENDPOINT, lane, of("action", action, "callId", call.getString("id"),
                "roomId", call.getString("roomId"), "payload", payload, "after", after));
    }

    private void consume(JSONObject next) throws Exception {
        if (call == null || !call.optString("id").equals(next.optString("id"))) return;
        call = next;
        String state = call.optString("status");
        if (!Arrays.asList("ringing", "connecting", "active", "preparing").contains(state)) {
            finish(false);
            return;
        }
        for (JSONObject signal : rows(next.optJSONArray("signals"))) {
            long seq = signal.optLong("seq");
            if (seq <= after) continue;
            JSONObject data = signal.getJSONObject("data");
            String type = signal.getString("kind");
            if (type.equals("offer") || type.equals("answer")) {
                if (!remoteDescription && peer != null) {
                    setDescription(new SessionDescription(SessionDescription.Type.fromCanonicalForm(type), data.getString("sdp")), false);
                    remoteDescription = true;
                    for (IceCandidate ice : remoteIce) peer.addIceCandidate(ice);
                    remoteIce.clear();
                }
            } else if (type.equals("ice")) {
                IceCandidate ice = new IceCandidate(Json.string(data, "sdpMid"), data.optInt("sdpMLineIndex"),
                        data.getString("candidate"));
                if (remoteDescription && peer != null) peer.addIceCandidate(ice); else remoteIce.add(ice);
            }
            after = seq;
        }
        render();
    }

    private void flushIce() throws Exception {
        while (call != null && ready && !localIce.isEmpty()) {
            IceCandidate ice = localIce.get(0);
            action("signal", of("kind", "ice", "data", of("candidate", ice.sdp, "sdpMid", ice.sdpMid,
                    "sdpMLineIndex", ice.sdpMLineIndex)));
            localIce.remove(0);
        }
    }

    private static synchronized void initializeFactory(MainActivity app) {
        if (initialized) return;
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(app.getApplicationContext())
                .setEnableInternalTracer(false).createInitializationOptions());
        initialized = true;
    }

    private void prepare(boolean video) throws Exception {
        connected = false;
        if (factory == null) {
            initializeFactory(app);
            egl = EglBase.create();
            factory = PeerConnectionFactory.builder()
                    .setVideoEncoderFactory(new DefaultVideoEncoderFactory(egl.getEglBaseContext(), true, true))
                    .setVideoDecoderFactory(new DefaultVideoDecoderFactory(egl.getEglBaseContext())).createPeerConnectionFactory();
        }
        List<PeerConnection.IceServer> servers = new ArrayList<>();
        for (JSONObject server : rows(config.optJSONArray("iceServers"))) {
            Object urls = server.opt("urls");
            List<String> addresses = new ArrayList<>();
            if (urls instanceof String url) addresses.add(url);
            else if (urls instanceof JSONArray entries) {
                for (int i = 0; i < entries.length(); i++) addresses.add(entries.getString(i));
            }
            if (!addresses.isEmpty()) servers.add(PeerConnection.IceServer.builder(addresses)
                    .setUsername(server.optString("username")).setPassword(server.optString("credential")).createIceServer());
        }
        PeerConnection.RTCConfiguration rtc = new PeerConnection.RTCConfiguration(servers);
        rtc.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
        if (config.optString("iceTransportPolicy").equals("relay")) rtc.iceTransportsType = PeerConnection.IceTransportsType.RELAY;
        String callId = call.getString("id");
        peer = factory.createPeerConnection(rtc, new PeerListener(callId));
        if (peer == null) throw new IOException("A call connection could not be prepared.");
        audio = app.getSystemService(AudioManager.class);
        audioMode = audio.getMode();
        speaker = audio.isSpeakerphoneOn();
        audio.setMode(AudioManager.MODE_IN_COMMUNICATION);
        if (video) audio.setSpeakerphoneOn(true);
        audioSource = factory.createAudioSource(new MediaConstraints());
        audioTrack = factory.createAudioTrack("audio", audioSource);
        peer.addTrack(audioTrack, java.util.Collections.singletonList("wingfactor"));
        if (video) {
            Camera2Enumerator enumerator = new Camera2Enumerator(app);
            String[] names = enumerator.getDeviceNames();
            String selected = Arrays.stream(names).filter(enumerator::isFrontFacing).findFirst()
                    .orElse(names.length == 0 ? "" : names[0]);
            camera = selected.isEmpty() ? null : enumerator.createCapturer(selected, null);
            if (camera == null) throw new IOException("No camera is available.");
            captureThread = SurfaceTextureHelper.create("WingFactor camera", egl.getEglBaseContext());
            videoSource = factory.createVideoSource(false);
            camera.initialize(captureThread, app.getApplicationContext(), videoSource.getCapturerObserver());
            camera.startCapture(960, 540, 24);
            videoTrack = factory.createVideoTrack("video", videoSource);
            peer.addTrack(videoTrack, java.util.Collections.singletonList("wingfactor"));
            VideoTrack track = videoTrack;
            app.handler.post(() -> {
                if (callId.equals(renderedId)) bindVideo(track, true);
            });
        }
    }

    private SessionDescription makeDescription(boolean offer) throws Exception {
        CompletableFuture<SessionDescription> future = new CompletableFuture<>();
        MediaConstraints constraints = new MediaConstraints();
        SdpObserver observer = new DescriptionObserver() {
            @Override public void onCreateSuccess(SessionDescription result) { future.complete(result); }
            @Override public void onCreateFailure(String error) { future.completeExceptionally(new IOException("Could not prepare call media.")); }
        };
        if (offer) peer.createOffer(observer, constraints); else peer.createAnswer(observer, constraints);
        return future.get(10, TimeUnit.SECONDS);
    }

    private void setDescription(SessionDescription description, boolean local) throws Exception {
        CompletableFuture<Void> future = new CompletableFuture<>();
        SdpObserver observer = new DescriptionObserver() {
            @Override public void onSetSuccess() { future.complete(null); }
            @Override public void onSetFailure(String error) { future.completeExceptionally(new IOException("The call media could not be connected.")); }
        };
        if (local) peer.setLocalDescription(observer, description); else peer.setRemoteDescription(observer, description);
        future.get(10, TimeUnit.SECONDS);
    }

    private void render() {
        JSONObject state = call;
        if (state == null) return;
        String id = state.optString("id");
        displayId = id;
        EglBase context = egl;
        app.handler.post(() -> show(state, id, context));
    }

    private void show(JSONObject state, String id, EglBase context) {
        if (app.isDestroyed() || !app.foreground() || !id.equals(displayId)) return;
        boolean video = state.optString("media").equals("video");
        boolean incoming = state.optBoolean("incoming") && state.optString("status").equals("ringing");
        if (incoming) app.getSystemService(android.app.NotificationManager.class)
                .cancel("call:" + state.optString("roomId"), 1);
        String label = incoming ? "Incoming " + (video ? "video" : "voice") + " call" : switch (state.optString("status")) {
            case "active" -> video ? "Video call connected" : "Voice call connected";
            case "connecting" -> "Connecting…";
            case "ringing" -> state.optBoolean("recipientRinging") ? "Ringing…" : "Calling…";
            default -> "Calling…";
        };
        if (!id.equals(renderedId)) {
            releasePanel();
            renderedId = id;
            dialog = new Dialog(app);
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
            dialog.setCancelable(false);
            LinearLayout panel = app.vertical();
            panel.setPadding(app.dp(16), app.dp(14), app.dp(16), app.dp(16));
            panel.setBackgroundColor(app.surface);
            if (video) {
                localVideo = new SurfaceViewRenderer(app);
                remoteVideo = new SurfaceViewRenderer(app);
                panel.addView(remoteVideo, new LinearLayout.LayoutParams(-1, app.dp(248)));
                panel.addView(localVideo, new LinearLayout.LayoutParams(-1, app.dp(116)));
                localVideo.setMirror(true);
            }
            status = app.addText(panel, label, 21, app.text, true);
            answer = app.action(panel, video ? "Answer with video" : "Answer", true, () -> {
                stopRing();
                app.mediaPermission(video, () -> withCallMedia(video, () -> accept(id)), () -> {
                    app.toast("Allow media access to answer the call.");
                    worker.execute(() -> finish(true));
                });
            });
            mute = app.action(panel, "Mute microphone", false, null);
            mute.setOnClickListener(view -> worker.execute(() -> {
                if (audioTrack == null) return;
                boolean enabled = !audioTrack.enabled();
                audioTrack.setEnabled(enabled);
                app.handler.post(() -> { if (id.equals(renderedId)) mute.setText(enabled ? "Mute microphone" : "Unmute microphone"); });
            }));
            toggleCamera = app.action(panel, "Turn camera off", false, null);
            toggleCamera.setOnClickListener(view -> worker.execute(() -> {
                if (videoTrack == null) return;
                boolean enabled = !videoTrack.enabled();
                try {
                    if (enabled) camera.startCapture(960, 540, 24);
                    else camera.stopCapture();
                    videoTrack.setEnabled(enabled);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
                app.handler.post(() -> { if (id.equals(renderedId)) toggleCamera.setText(enabled ? "Turn camera off" : "Turn camera on"); });
            }));
            end = app.action(panel, "Hang up", true, () -> worker.execute(() -> finish(true)));
            dialog.setContentView(panel);
            dialog.show();
            Window window = dialog.getWindow();
            if (window != null) {
                window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                window.setLayout(Math.min(app.getResources().getDisplayMetrics().widthPixels - app.dp(24), app.dp(490)), -2);
            }
        }
        if (video && context != null && localVideo != null && !videoInitialized) initializeVideo(context);
        status.setText(label);
        answer.setVisibility(incoming ? View.VISIBLE : View.GONE);
        boolean controls = label.startsWith("Connecting") || label.endsWith("connected");
        mute.setVisibility(controls ? View.VISIBLE : View.GONE);
        toggleCamera.setVisibility(controls && video ? View.VISIBLE : View.GONE);
        end.setText(incoming ? "Decline" : controls ? "Hang up" : "Cancel call");
        if (incoming && ringtone == null) playRing();
        else if (!incoming) stopRing();
    }

    private boolean videoInitialized;

    private void initializeVideo(EglBase context) {
        if (videoInitialized || localVideo == null) return;
        localVideo.init(context.getEglBaseContext(), null);
        remoteVideo.init(context.getEglBaseContext(), null);
        videoInitialized = true;
        if (attachedLocal != null) attachedLocal.addSink(localVideo);
        if (attachedRemote != null) attachedRemote.addSink(remoteVideo);
    }

    private void bindVideo(VideoTrack track, boolean local) {
        SurfaceViewRenderer target = local ? localVideo : remoteVideo;
        VideoTrack previous = local ? attachedLocal : attachedRemote;
        if (previous == track || target == null) return;
        if (previous != null && videoInitialized) previous.removeSink(target);
        if (local) attachedLocal = track; else attachedRemote = track;
        if (videoInitialized) track.addSink(target);
    }

    private void playRing() {
        try {
            if (ringtone == null) ringtone = RingtoneManager.getRingtone(app, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE));
            if (ringtone != null) {
                if (!ringtone.isPlaying()) ringtone.play();
                app.handler.postDelayed(ringAgain, 3500);
            }
        } catch (RuntimeException unavailable) {
            stopRing();
        }
    }

    private void stopRing() {
        app.handler.removeCallbacks(ringAgain);
        if (ringtone != null) ringtone.stop();
        ringtone = null;
    }

    private void releasePanel() {
        stopRing();
        if (videoInitialized) {
            if (attachedLocal != null) attachedLocal.removeSink(localVideo);
            if (attachedRemote != null) attachedRemote.removeSink(remoteVideo);
            localVideo.release();
            remoteVideo.release();
        }
        attachedLocal = null;
        attachedRemote = null;
        localVideo = null;
        remoteVideo = null;
        videoInitialized = false;
        if (dialog != null) dialog.dismiss();
        dialog = null;
        renderedId = "";
    }

    private void fail(Exception error) {
        finish(true);
        app.handler.post(() -> {
            if (app.foreground() && !app.isDestroyed()) app.toast(error instanceof Api.Failure ? error.getMessage()
                    : "The call could not connect. Check your connection and permissions.");
        });
    }

    private void finish(boolean notify) {
        stopCallMedia();
        JSONObject ending = call;
        String endingLane = lane;
        boolean decline = ending != null && ending.optBoolean("incoming") && !ready;
        call = null;
        displayId = "";
        ready = false;
        remoteDescription = false;
        after = 0;
        connected = false;
        localIce.clear();
        remoteIce.clear();
        PeerConnection oldPeer = peer;
        VideoTrack oldVideo = videoTrack;
        AudioTrack oldAudio = audioTrack;
        AudioSource oldAudioSource = audioSource;
        VideoSource oldVideoSource = videoSource;
        SurfaceTextureHelper oldCapture = captureThread;
        if (camera != null) {
            try { camera.stopCapture(); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            camera.dispose();
        }
        camera = null;
        peer = null;
        videoTrack = null;
        audioTrack = null;
        videoSource = null;
        audioSource = null;
        captureThread = null;
        if (oldPeer != null) oldPeer.close();
        if (audio != null) {
            audio.setMode(audioMode);
            audio.setSpeakerphoneOn(speaker);
            audio = null;
        }
        app.handler.post(() -> {
            releasePanel();
            if (oldPeer != null) oldPeer.dispose();
            if (oldVideo != null) oldVideo.dispose();
            if (oldAudio != null) oldAudio.dispose();
            if (oldVideoSource != null) oldVideoSource.dispose();
            if (oldAudioSource != null) oldAudioSource.dispose();
            if (oldCapture != null) oldCapture.dispose();
        });
        if (ending != null && notify && endingLane != null) {
            try {
                app.api.post(ENDPOINT, endingLane, of("action", decline ? "decline" : "end", "callId",
                        ending.optString("id"), "roomId", ending.optString("roomId"), "payload", of()));
            } catch (Exception ignored) { /* Server expiry handles interrupted hangups. */ }
        }
    }

    private final class PeerListener implements PeerConnection.Observer {
        private final String id;

        PeerListener(String id) { this.id = id; }

        @Override public void onSignalingChange(PeerConnection.SignalingState state) {}
        @Override public void onIceConnectionChange(PeerConnection.IceConnectionState state) {}
        @Override public void onIceConnectionReceivingChange(boolean receiving) {}
        @Override public void onIceGatheringChange(PeerConnection.IceGatheringState state) {}
        @Override public void onIceCandidatesRemoved(IceCandidate[] candidates) {}
        @Override public void onAddStream(MediaStream stream) {}
        @Override public void onRemoveStream(MediaStream stream) {}
        @Override public void onDataChannel(DataChannel channel) {}
        @Override public void onRenegotiationNeeded() {}

        @Override public void onIceCandidate(IceCandidate ice) {
            if (worker.isShutdown()) return;
            worker.execute(() -> {
                if (call == null || !id.equals(call.optString("id"))) return;
                localIce.add(ice);
                try { flushIce(); } catch (Exception ignored) { /* Poll retries the pending candidate. */ }
            });
        }

        @Override public void onTrack(RtpTransceiver transceiver) {
            if (transceiver.getReceiver().track() instanceof VideoTrack track) {
                app.handler.post(() -> { if (id.equals(renderedId)) bindVideo(track, false); });
            }
        }

        @Override public void onConnectionChange(PeerConnection.PeerConnectionState state) {
            if (worker.isShutdown()) return;
            worker.execute(() -> {
                if (call == null || !id.equals(call.optString("id"))) return;
                if (state == PeerConnection.PeerConnectionState.CONNECTED && !connected) {
                    try {
                        consume(action("connected", of()));
                        connected = true;
                    } catch (Exception ignored) {}
                } else if (state == PeerConnection.PeerConnectionState.FAILED) {
                    fail(new IOException("The call connection failed."));
                } else if (state == PeerConnection.PeerConnectionState.DISCONNECTED) {
                    worker.schedule(() -> {
                        if (peer != null && call != null && id.equals(call.optString("id"))
                                && peer.connectionState() == PeerConnection.PeerConnectionState.DISCONNECTED) {
                            fail(new IOException("The call connection timed out."));
                        }
                    }, 12, TimeUnit.SECONDS);
                }
            });
        }
    }

    private abstract static class DescriptionObserver implements SdpObserver {
        @Override public void onCreateSuccess(SessionDescription description) {}
        @Override public void onSetSuccess() {}
        @Override public void onCreateFailure(String message) {}
        @Override public void onSetFailure(String message) {}
    }
}
