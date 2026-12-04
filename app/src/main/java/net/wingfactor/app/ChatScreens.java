package net.wingfactor.app;

import android.app.AlertDialog;
import android.content.Intent;
import android.media.MediaRecorder;
import android.net.Uri;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static net.wingfactor.app.Json.of;
import static net.wingfactor.app.Json.rows;
import static net.wingfactor.app.Json.string;
import static net.wingfactor.app.MainActivity.value;

final class ChatScreens {
    private static final int MAX_ATTACHMENT = 25 * 1024 * 1024;
    private static final int MULTILINE = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("d MMM, h:mm a", Locale.ENGLISH)
            .withZone(ZoneId.systemDefault());
    private static final String[] FILTERS = {"All", "Unread", "Waiting", "Closed", "Open"};
    private static final String[] EMOJI = {"🙂", "👍", "🙏", "✅", "🎉", "❤️", "👋", "🙌", "😊", "👌", "⚠️", "📎"};
    private final MainActivity app;
    private final Api api;
    private final RtcCalls calls;
    private final ChatRealtime realtime;
    private final BookingDashboard dashboard;
    private String notificationRoom;
    private JSONObject realtimeConfig;
    private long lastRealtimeConnect;
    private long lastActivity;
    private long lastRefresh;
    private final Map<String, Typing> typers = new LinkedHashMap<>();
    private final Runnable expireTyping = this::showTyping;

    private record Typing(String roomId, String role, long until) {}
    private final String tabId = UUID.randomUUID().toString();
    private final Runnable refreshLoop = this::refresh;
    private final Runnable typingTimer = () -> activity(true, false);
    private String lane;
    private JSONObject user;
    private JSONObject room;
    private List<JSONObject> rooms = java.util.Collections.emptyList();
    private final Map<Long, JSONObject> older = new LinkedHashMap<>();
    private String lastRender = "";
    private long lastRead;
    private long lastTypingSent;
    private boolean typing;
    private boolean loading;
    private int failures;
    private TextView typingText;
    private LinearLayout messages;
    private LinearLayout roomList;
    private EditText searchInput;
    private EditText composer;
    private Button attach;
    private Button send;
    private Button olderButton;
    private Button record;
    private MediaRecorder recorder;
    private java.io.File recordingFile;
    private long recordingStarted;
    private Attachment attachment;
    private String uploadedId;
    private String sendNonce;
    private String sendSignature;
    private int filter;
    private long visibleGeneration = -1;

    ChatScreens(MainActivity app) {
        this.app = app;
        api = app.api;
        calls = new RtcCalls(app);
        dashboard = new BookingDashboard(app, this::inbox, this::handleFailure);
        realtime = new ChatRealtime(app.handler, () -> {
            long now = android.os.SystemClock.elapsedRealtime();
            if (now - lastRefresh > 1600) queue(100);
        }, this::receiveTyping);
    }

    void restore() {
        String previous = app.vault.get(NativePush.ACTIVE_LANE);
        if (Api.CHAT_STAFF.equals(previous) || Api.CHAT_MEMBER.equals(previous)) boot(previous);
        else entry();
    }

    void restoreForNotification(String target) {
        if (target != null && target.matches("[A-Za-z0-9_-]{10,100}")) notificationRoom = target;
        restore();
    }

    void entry() {
        leave();
        app.screen("Support chat", null);
        app.action(app.body, "Member conversation", true, () -> boot(Api.CHAT_MEMBER));
        app.action(app.body, "Staff workspace", false, () -> boot(Api.CHAT_STAFF));
    }

    void destroy() { stopRecording(false); realtime.stop(); calls.close(); }

    void leave() {
        NativePush.visible(null);
        stopRecording(false);
        calls.signedOut();
        realtime.stop();
        realtimeConfig = null;
        typers.clear();
        if (room != null && app.foreground()) activity(false, false);
        app.handler.removeCallbacks(refreshLoop);
        app.handler.removeCallbacks(typingTimer);
        app.handler.removeCallbacks(expireTyping);
        visibleGeneration = -1;
        loading = false;
        failures = 0;
        lane = null;
        user = null;
        room = null;
        rooms = java.util.Collections.emptyList();
        messages = null;
        older.clear();
        attachment = null;
        uploadedId = null;
        sendNonce = null;
        sendSignature = null;
    }

    void paused() {
        NativePush.visible(null);
        stopRecording(false);
        calls.foreground(false);
        realtime.stop();
        app.handler.removeCallbacks(refreshLoop);
        app.handler.removeCallbacks(typingTimer);
        if (room != null && visibleGeneration == app.generation()) activity(false, false);
    }

    void resumed() {
        calls.foreground(true);
        if (visibleGeneration == app.generation() && user != null) {
            connectRealtime();
            if (room != null) activity(true, false);
            NativePush.sync(app, lane);
            queue(0);
        }
    }

    void link(String existing) {
        leave();
        app.screen("Open a private conversation", this::entry);
        memberForm(existing);
    }

    private void boot(String roleLane) {
        app.screen(roleLane.equals(Api.CHAT_STAFF) ? "Staff workspace" : "Member conversation", this::entry);
        app.action(app.body, "Retry connection", false, () -> boot(roleLane));
        app.task(null, "Connecting…", () -> api.get(Api.SUPPORT + "me", roleLane), data -> signedIn(roleLane, data), failure -> {
            if (failure instanceof Api.Failure unavailable && unavailable.status == 401) {
                api.clear(roleLane);
                NativePush.clear(app, roleLane);
                notificationRoom = null;
                if (roleLane.equals(Api.CHAT_STAFF)) staffLogin();
                else {
                    app.screen("Open a private conversation", this::entry);
                    memberForm("");
                }
            } else app.problem(failure);
        });
    }

    private void memberForm(String existing) {
        app.addText(app.body, "Use the private link you received from WingFactor.", 16, app.muted, false);
        EditText input = app.field(app.body, "Private support link", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI, existing);
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        Button open = app.action(app.body, "Open conversation", true, null);
        open.setOnClickListener(view -> {
            String key = memberKey(value(input));
            if (key.isEmpty()) { app.notice("Enter a valid WingFactor private support link."); return; }
            app.hideKeyboard();
            app.task(open, "Opening conversation…", () -> {
                api.post(path("client/session"), Api.CHAT_MEMBER, of("key", key));
                return api.get(path("me"), Api.CHAT_MEMBER);
            }, data -> signedIn(Api.CHAT_MEMBER, data));
        });
    }

    static String memberKey(String value) {
        try {
            java.net.URI uri = java.net.URI.create(value);
            if (!"https".equals(uri.getScheme()) || uri.getUserInfo() != null
                    || (uri.getPort() != -1 && uri.getPort() != 443) || uri.getPath() == null) return "";
            String prefix;
            if ("wingfactor.net".equals(uri.getHost())) prefix = "/support/c/";
            else if ("wingfactor-support-chat.netlify.app".equals(uri.getHost())) prefix = "/c/";
            else return "";
            if (!uri.getPath().matches(prefix + "[A-Za-z0-9_-]{10,100}")) return "";
            String fragment = uri.getRawFragment();
            if (fragment != null && fragment.matches("key=[A-Za-z0-9_-]{10,100}")) return fragment.substring(4);
        } catch (IllegalArgumentException invalid) {
            return "";
        }
        return "";
    }

    private void staffLogin() {
        app.screen("Staff sign-in", this::entry);
        EditText username = app.field(app.body, "Username", InputType.TYPE_CLASS_TEXT, "");
        EditText password = app.field(app.body, "Password", MainActivity.passwordType(), "");
        Button signIn = app.action(app.body, "Sign in", true, null);
        signIn.setOnClickListener(view -> {
            String name = value(username);
            String secret = password.getText().toString();
            if (name.isEmpty() || secret.isEmpty()) { app.notice("Enter your username and password."); return; }
            app.hideKeyboard();
            app.task(signIn, "Signing in…", () -> {
                api.post(path("login"), Api.CHAT_STAFF, of("username", name, "password", secret));
                return api.get(path("me"), Api.CHAT_STAFF);
            }, data -> signedIn(Api.CHAT_STAFF, data));
        });
    }

    private void signedIn(String newLane, JSONObject data) {
        user = data.optJSONObject("user");
        lane = newLane;
        room = null;
        if (user == null) {
            app.notice("Your account could not be loaded.");
            return;
        }
        NativePush.activate(app, newLane, user.optString("id"));
        calls.session(newLane, data.optJSONObject("calls"));
        realtimeConfig = data.optJSONObject("realtime");
        connectRealtime();
        if (member() || notificationRoom != null) {
            app.task(null, "Loading conversation…", () -> api.array(path("rooms"), newLane), list -> {
                rooms = rows(list);
                String target = notificationRoom;
                notificationRoom = null;
                if (member()) {
                    if (!rooms.isEmpty()) openRoom(rooms.get(0));
                    else app.notice("This conversation is unavailable.");
                } else {
                    for (JSONObject item : rooms) {
                        if (item.optString("id").equals(target)) {
                            openRoom(item);
                            return;
                        }
                    }
                    inbox();
                }
            }, this::handleFailure);
        } else inbox();
    }

    private void inbox() {
        stopRecording(false);
        if (room != null) activity(false, false);
        NativePush.visible(null);
        room = null;
        loading = false;
        app.screen("Support workspace", this::entry);
        visibleGeneration = app.generation();
        app.addText(app.body, user.optString("name"), 16, app.muted, true);
        app.action(app.body, "Sign out", false, this::logout);
        app.action(app.body, "Alerts", false, this::alerts);
        app.action(app.body, "Change password", false, this::password);
        if (admin()) {
            app.action(app.body, "Booked slots dashboard", false, dashboard::open);
            app.action(app.body, "Start a conversation", true, () -> roomEditor(null));
            app.action(app.body, "Your team", false, this::team);
        }
        app.action(app.body, "Notifications", false, this::notifications);
        searchInput = app.field(app.body, "Search conversations", InputType.TYPE_CLASS_TEXT, "");
        searchInput.addTextChangedListener(onChange(this::renderRooms));
        Button filters = app.action(app.body, FILTERS[filter], false, null);
        filters.setOnClickListener(view -> app.choose("Show conversations", FILTERS, choice -> {
            filter = choice;
            filters.setText(FILTERS[filter]);
            renderRooms();
        }));
        app.action(app.body, "Refresh conversations", false, () -> queue(0));
        roomList = app.vertical();
        app.body.addView(roomList);
        renderRooms();
        queue(0);
    }

    private void renderRooms() {
        if (roomList == null) return;
        roomList.removeAllViews();
        String query = value(searchInput).toLowerCase(Locale.ROOT);
        for (JSONObject item : rooms) {
            boolean closed = item.optString("status").equals("closed");
            if (filter == 3 ? !closed : closed) continue;
            if (filter == 0 && item.optInt("unread") == 0 && string(item, "waitingSince").isEmpty()) continue;
            if (filter == 1 && item.optInt("unread") == 0) continue;
            if (filter == 2 && string(item, "waitingSince").isEmpty()) continue;
            String contact = string(item.optJSONObject("private"), "contact");
            String name = name(item);
            if (!(name + " " + item.optString("code") + " " + contact).toLowerCase(Locale.ROOT).contains(query)) continue;
            String suffix = item.optInt("unread") > 0 ? " · " + item.optInt("unread") + " unread" : "";
            if (item.optBoolean("notificationsMuted")) suffix += " · Muted";
            app.action(roomList, name + suffix, false, () -> openRoom(item));
        }
        if (roomList.getChildCount() == 0) app.addText(roomList, "No conversations in this view.", 15, app.muted, false);
    }

    private void openRoom(JSONObject item) {
        room = item;
        older.clear();
        lastRead = 0;
        lastPage = java.util.Collections.emptyList();
        lastRender = "";
        loading = false;
        failures = 0;
        typing = false;
        lastTypingSent = 0;
        attachment = null;
        uploadedId = null;
        sendNonce = null;
        sendSignature = null;
        boolean closed = item.optString("status").equals("closed");
        app.screen(member() ? "WingFactor Support" : name(item), member() ? this::entry : this::inbox);
        visibleGeneration = app.generation();
        if (member()) {
            app.action(app.body, "Sign out", false, this::logout);
            app.action(app.body, "Notifications", false, this::notifications);
        }
        if (admin()) app.action(app.body, "Conversation settings", false, this::roomSettings);
        if (!member()) {
            JSONObject details = item.optJSONObject(admin() ? "private" : "client");
            String notes = string(details, "notes");
            if (!notes.trim().isEmpty()) app.addText(app.body, notes, 14, app.muted, false);
        }
        if (closed) app.addText(app.body, "This conversation is closed.", 15, app.muted, true);
        olderButton = app.action(app.body, "Load earlier messages", false, this::loadOlder);
        olderButton.setVisibility(View.GONE);
        messages = app.vertical();
        app.body.addView(messages);
        typingText = null;
        if (!closed) {
            app.action(app.body, "Call", false, () -> app.choose("Call type", new String[]{"Voice call", "Video call"},
                    selected -> {
                        if (recorder != null) app.notice("Finish the voice note before calling.");
                        else calls.start(item.optString("id"), selected == 1);
                    }));
            compose();
        }
        activity(true, false);
        queue(0);
    }

    private void compose() {
        LinearLayout footer = app.vertical();
        footer.setPadding(app.dp(12), app.dp(5), app.dp(12), app.dp(8));
        footer.setBackgroundColor(app.surface);
        typingText = app.addText(footer, "", 13, app.muted, false);
        typingText.setVisibility(View.GONE);
        composer = app.field(footer, "Message", MULTILINE, "");
        composer.setMaxLines(3);
        LinearLayout bar = app.horizontal();
        footer.addView(bar);
        attach = app.button("Attach", false, () -> {
            if (send != null && !send.isEnabled()) return;
            app.choose("Attach a file", new String[]{"Choose from device", "Take a photo", "Remove attachment"}, choice -> {
                if (choice == 2) setAttachment(null);
                else if (choice == 1) app.capture(photo -> {
                    setAttachment(photo);
                    send();
                });
                else app.pick(new String[]{"*/*"}, 1, MAX_ATTACHMENT, result -> setAttachment(result.get(0)));
            });
        });
        bar.addView(attach, new LinearLayout.LayoutParams(0, -2, 1));
        bar.addView(app.button("Emoji", false, () -> app.choose("Emoji", EMOJI, choice -> composer.getText().insert(
                Math.max(0, composer.getSelectionStart()), EMOJI[choice]))), new LinearLayout.LayoutParams(0, -2, 1));
        record = app.button("Voice note", false, () -> {
            if (recorder != null) stopRecording(true);
            else if (calls.active()) app.notice("Finish the call before recording.");
            else app.mediaPermission(false, this::startRecording, () -> app.notice("Allow microphone access to record."));
        });
        bar.addView(record, new LinearLayout.LayoutParams(0, -2, 1));
        send = app.button("Send", true, this::send);
        bar.addView(send, new LinearLayout.LayoutParams(0, -2, 1));
        composer.addTextChangedListener(onChange(() -> {
            if (value(composer).isEmpty()) return;
            long now = android.os.SystemClock.elapsedRealtime();
            if (!typing || now - lastTypingSent > 5_000) {
                typing = true;
                lastTypingSent = now;
                activity(true, true);
            }
            app.handler.removeCallbacks(typingTimer);
            app.handler.postDelayed(typingTimer, 3_000);
        }));
        app.footer(footer);
    }

    private void startRecording() {
        if (!isViewing() || room == null || calls.active() || recorder != null) return;
        try {
            recordingFile = java.io.File.createTempFile("recording-", ".m4a", app.getCacheDir());
            recorder = android.os.Build.VERSION.SDK_INT >= 31 ? new MediaRecorder(app) : new MediaRecorder();
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC);
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            recorder.setOutputFile(recordingFile.getAbsolutePath());
            recorder.setMaxDuration(5 * 60 * 1000);
            recorder.setOnInfoListener((source, what, extra) -> {
                if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) stopRecording(true);
            });
            recorder.prepare();
            recorder.start();
            recordingStarted = android.os.SystemClock.elapsedRealtime();
            record.setText("Stop");
            app.notice("Recording voice note…");
        } catch (Exception unavailable) {
            stopRecording(false);
            app.notice("The microphone could not start recording.");
        }
    }

    private void stopRecording(boolean keep) {
        if (recorder == null && recordingFile == null) return;
        MediaRecorder active = recorder;
        java.io.File recording = recordingFile;
        recorder = null;
        recordingFile = null;
        if (active != null) {
            try { active.stop(); }
            catch (RuntimeException stopped) {
                if (android.os.SystemClock.elapsedRealtime() - recordingStarted < 1000) keep = false;
            } finally { active.release(); }
        }
        if (record != null) record.setText("Voice note");
        if (!keep || recording == null) {
            if (recording != null) recording.delete();
            if (keep) app.notice("The voice note was empty.");
            else if (isViewing()) app.notice("");
            return;
        }
        app.task(null, "Reading voice note…", () -> {
            try (java.io.InputStream stream = new java.io.FileInputStream(recording)) {
                byte[] bytes = Api.read(stream, MAX_ATTACHMENT);
                if (bytes.length == 0) throw new IOException("The voice note was empty.");
                return new Attachment("Voice-note.m4a", "audio/mp4", bytes);
            } finally { recording.delete(); }
        }, this::setAttachment);
    }

    private void setAttachment(Attachment file) {
        attachment = file;
        uploadedId = null;
        sendSignature = null;
        attach.setText(file == null ? "Attach" : file.name);
    }

    private void send() {
        String body = value(composer);
        Attachment file = attachment;
        if (recorder != null) {
            app.notice("Stop the voice recording before sending.");
            return;
        }
        if (body.isEmpty() && file == null) return;
        if (body.length() > 10000) { app.notice("Keep messages to 10,000 characters or fewer."); return; }
        String session = lane;
        String roomPath = conversation(room);
        String currentSignature = body + "\u0000" + (file == null ? "" : file.name);
        if (!currentSignature.equals(sendSignature)) {
            sendSignature = currentSignature;
            sendNonce = UUID.randomUUID().toString();
        }
        String nonce = sendNonce;
        String previous = uploadedId;
        app.task(send, "Sending…", () -> {
            String id = previous;
            if (file != null && id == null) {
                id = api.attachment(roomPath + "/upload", session, file).getString("attachmentId");
                String prepared = id;
                app.handler.post(() -> {
                    if (file == attachment && nonce.equals(sendNonce)) uploadedId = prepared;
                });
            }
            return api.post(roomPath + "/messages", session, of("body", body, "attachmentId", id, "nonce", nonce));
        }, result -> {
            if (value(composer).equals(body)) composer.setText("");
            setAttachment(null);
            sendNonce = null;
            activity(true, false);
            queue(0);
        }, this::handleFailure);
    }

    private void refresh() {
        if (!isViewing() || loading) return;
        loading = true;
        long now = android.os.SystemClock.elapsedRealtime();
        lastRefresh = now;
        if (!realtime.connected() && now - lastRealtimeConnect > 35_000) connectRealtime();
        if (room != null && now - lastActivity >= 9000) activity(true, typing);
        String currentLane = lane;
        JSONObject selected = room;
        if (selected != null) {
            String endpoint = conversation(selected);
            app.task(null, "", () -> api.get(endpoint + "/messages", currentLane), data -> {
                loading = false;
                failures = 0;
                renderMessages(data, true);
                queue(2700);
            }, this::refreshFailure);
        } else {
            app.task(null, "", () -> {
                List<JSONObject> current = rows(api.array(path("rooms"), currentLane));
                JSONArray unread = new JSONArray();
                for (JSONObject item : current) if (item.optInt("unread") > 0 && unread.length() < 500) unread.put(item.optString("id"));
                if (unread.length() > 0) api.post(path("delivered"), currentLane, of("roomIds", unread));
                return current;
            }, data -> {
                loading = false;
                failures = 0;
                if (!data.toString().equals(rooms.toString())) {
                    rooms = data;
                    renderRooms();
                }
                queue(6500);
            }, this::refreshFailure);
        }
    }

    private void refreshFailure(Exception failure) {
        loading = false;
        failures++;
        handleFailure(failure);
        queue(Math.min(45_000L, 3000L << Math.min(failures, 4)));
    }

    private void handleFailure(Exception failure) {
        if (failure instanceof Api.Failure unavailable && unavailable.status == 401) {
            String previous = lane;
            if (previous != null) {
                api.clear(previous);
                NativePush.clear(app, previous);
            }
            leave();
            if (previous != null) boot(previous); else entry();
            app.notice("Your support session expired.");
        } else app.problem(failure);
    }

    private void queue(long delayMillis) {
        app.handler.removeCallbacks(refreshLoop);
        if (isViewing()) app.handler.postDelayed(refreshLoop, delayMillis);
    }

    private boolean isViewing() {
        return app.foreground() && visibleGeneration == app.generation() && user != null;
    }

    private void renderMessages(JSONObject data, boolean latest) {
        JSONArray payload = data.optJSONArray("messages");
        if (payload == null) return;
        List<JSONObject> received = rows(payload);
        if (received.isEmpty() && messages.getChildCount() == 0) {
            app.addText(messages, "No messages yet.", 15, app.muted, false);
        }
        if (!latest) for (JSONObject row : received) older.put(row.optLong("seq"), row);
        if (!latest || older.isEmpty()) olderButton.setVisibility(data.optBoolean("hasMore") ? View.VISIBLE : View.GONE);
        if (latest) {
            lastPage = received;
            long seq = received.isEmpty() ? 0 : received.get(received.size() - 1).optLong("seq");
            if (seq > lastRead) {
                String target = conversation(room) + "/read";
                String currentLane = lane;
                app.task(null, "", () -> api.post(target, currentLane, of("seq", seq)),
                        response -> lastRead = Math.max(lastRead, seq), failure -> {});
            }
        }
        Map<Long, JSONObject> combined = new java.util.TreeMap<>(older);
        for (JSONObject row : lastPage) combined.put(row.optLong("seq"), row);
        String fingerprint = combined.values().toString();
        if (fingerprint.equals(lastRender) || combined.isEmpty()) return;
        lastRender = fingerprint;
        boolean nearEnd = app.scroll.getChildAt(0).getBottom() - app.scroll.getHeight() - app.scroll.getScrollY() < app.dp(130);
        boolean first = messages.getChildCount() == 0;
        int beforeHeight = app.body.getHeight();
        int beforeScroll = app.scroll.getScrollY();
        messages.removeAllViews();
        String previous = "";
        for (JSONObject row : combined.values()) {
            String sender = row.optString("sender");
            messageBubble(row, !sender.equals(previous));
            previous = sender;
        }
        if (latest && (first || nearEnd)) app.scroll.post(() -> app.scroll.fullScroll(View.FOCUS_DOWN));
        if (!latest) app.scroll.post(() -> app.scroll.scrollTo(0, beforeScroll + app.body.getHeight() - beforeHeight));
    }

    private List<JSONObject> lastPage = java.util.Collections.emptyList();

    private void loadOlder() {
        long oldest = older.keySet().stream().mapToLong(Long::longValue).min()
                .orElse(lastPage.isEmpty() ? Long.MAX_VALUE : lastPage.get(0).optLong("seq"));
        String endpoint = conversation(room) + "/messages?before=" + oldest;
        String currentLane = lane;
        app.task(olderButton, "Loading earlier messages…", () -> api.get(endpoint, currentLane),
                data -> renderMessages(data, false), this::handleFailure);
    }

    private void messageBubble(JSONObject row, boolean showSender) {
        LinearLayout bubble = app.card(messages);
        String sender = row.optBoolean("own") ? "You" : row.optString("sender", "WingFactor Support");
        if (showSender) app.addText(bubble, sender, 14, app.accent, true);
        boolean deleted = row.optLong("deleted_at") > 0 || !string(row, "deleted_at").isEmpty();
        String body = deleted ? (row.optBoolean("deleted_by_me") ? "You deleted this message" : "This message was deleted")
                : string(row, "body");
        TextView value = app.addText(bubble, body, 16, app.text, false);
        if (!deleted) {
            View.OnLongClickListener options = view -> {
                messageOptions(row, body);
                return true;
            };
            value.setOnLongClickListener(options);
            bubble.setOnLongClickListener(options);
            String attachmentId = string(row, "attachment_id");
            if (!attachmentId.isEmpty()) {
                Button download = app.action(bubble, row.optBoolean("attachment_expired") ? "Attachment expired"
                        : row.optString("filename", "Open attachment"), false, null);
                download.setEnabled(!row.optBoolean("attachment_expired"));
                download.setOnClickListener(view -> {
                    String currentLane = lane;
                    app.task(download, "Preparing attachment…", () -> api.media(path("media/" + Api.encode(attachmentId)
                            + "?download=1"), currentLane), app::external, this::handleFailure);
                });
            }
        }
        long created = row.optLong("created_at");
        String time = created > 0 ? TIME.format(Instant.ofEpochMilli(created)) : "";
        String receipt = switch (row.optString("delivery")) {
            case "read" -> " · ✓✓ Read";
            case "delivered" -> " · ✓✓ Delivered";
            case "sent" -> " · ✓ Sent";
            default -> "";
        };
        app.addText(bubble, time + receipt, 12, row.optString("delivery").equals("read") ? app.accent : app.muted, false);
    }

    private void messageOptions(JSONObject message, String body) {
        List<String> actions = new ArrayList<>();
        if (!body.trim().isEmpty()) actions.add("Copy text");
        if (admin() || message.optBoolean("own")) actions.add("Delete for everyone");
        if (actions.isEmpty()) return;
        app.choose("Message options", actions.toArray(new String[0]), i -> {
            if (actions.get(i).equals("Copy text")) app.copy("Message", body, true);
            else app.confirm("Delete for everyone", "Remove this message from the conversation?", "Delete", () -> {
                String endpoint = conversation(room) + "/messages/" + Api.encode(message.optString("id"));
                String currentLane = lane;
                app.task(null, "Deleting…", () -> api.requestObject("DELETE", endpoint, currentLane, null),
                        ignored -> {
                            older.remove(message.optLong("seq"));
                            queue(0);
                        }, this::handleFailure);
            });
        });
    }

    private void activity(boolean active, boolean nowTyping) {
        if (room == null || lane == null) return;
        NativePush.visible(active && app.foreground() ? room.optString("id") : null);
        typing = nowTyping;
        lastActivity = android.os.SystemClock.elapsedRealtime();
        String id = room.optString("id");
        String currentLane = lane;
        app.task(null, "", () -> api.post(path("activity"), currentLane,
                of("tabId", tabId, "roomId", id, "active", active, "typing", nowTyping)), response -> {}, failure -> {});
    }

    private void connectRealtime() {
        if (!app.foreground()) return;
        lastRealtimeConnect = android.os.SystemClock.elapsedRealtime();
        realtime.connect(realtimeConfig);
    }

    private void receiveTyping(JSONObject payload) {
        if (!isViewing() || room == null || typingText == null) return;
        String subject = payload.optString("subject");
        String roomId = payload.optString("roomId");
        String role = payload.optString("role");
        if (subject.isEmpty() || subject.equals(user.optString("id")) || !room.optString("id").equals(roomId)
                || !java.util.Arrays.asList("client", "agent", "admin").contains(role)) return;
        long ttl = Math.min(payload.optLong("ttl"), 6000);
        if (payload.optBoolean("typing") && ttl > 0) {
            typers.put(subject, new Typing(roomId, role, android.os.SystemClock.elapsedRealtime() + ttl));
        } else typers.remove(subject);
        showTyping();
    }

    private void showTyping() {
        app.handler.removeCallbacks(expireTyping);
        if (!isViewing() || room == null || typingText == null) return;
        long now = android.os.SystemClock.elapsedRealtime();
        typers.values().removeIf(item -> item.until <= now || !item.roomId.equals(room.optString("id")));
        long expires = Long.MAX_VALUE;
        String label = "";
        for (Typing item : typers.values()) {
            expires = Math.min(item.until, expires);
            label = item.role.equals("client") ? "Member is typing…" : "WingFactor Support is typing…";
        }
        typingText.setText(typers.size() > 1 ? "People are typing…" : label);
        typingText.setVisibility(label.isEmpty() ? View.GONE : View.VISIBLE);
        if (expires != Long.MAX_VALUE) app.handler.postDelayed(expireTyping, Math.max(20, expires - now));
    }

    private void logout() {
        String previous = lane;
        NativePush.clear(app, previous);
        app.task(null, "Signing out…", () -> {
            try { return api.post(path("logout"), previous, of()); }
            finally { api.clear(previous); }
        }, result -> entry(), failure -> {
            entry();
            app.notice("Signed out on this device.");
        });
    }

    private void notifications() {
        app.notificationPermission(() -> NativePush.register(app, lane,
                () -> app.toast("Notifications enabled."), app::problem));
    }

    private void password() {
        app.screen("Change password", this::inbox);
        EditText current = app.field(app.body, "Current password", MainActivity.passwordType(), "");
        EditText newPassword = app.field(app.body, "New password", MainActivity.passwordType(), "");
        Button change = app.action(app.body, "Change password", true, null);
        change.setOnClickListener(view -> {
            String oldValue = current.getText().toString();
            String newValue = newPassword.getText().toString();
            if (newValue.length() < 14 || newValue.length() > 200) {
                app.notice("Use a password with 14–200 characters.");
                return;
            }
            String currentLane = lane;
            app.task(change, "Changing password…", () -> api.post(path("password"), currentLane,
                    of("current", oldValue, "password", newValue)), result -> boot(currentLane), this::handleFailure);
        });
    }

    private void alerts() {
        app.screen("Support alerts", this::inbox);
        String active = lane;
        app.task(null, "Loading alerts…", () -> api.array(path("alerts"), active), data -> {
            List<JSONObject> alerts = rows(data);
            if (alerts.isEmpty()) app.addText(app.body, "No pending alerts.", 15, app.muted, false);
            for (JSONObject alert : alerts) {
                LinearLayout card = app.card(app.body);
                app.addText(card, alert.optString("kind") + " · " + alert.optString("code"), 17, app.text, true);
                app.addText(card, alert.optString("body"), 15, app.muted, false);
                for (JSONObject candidate : rooms) if (candidate.optString("id").equals(alert.optString("room_id"))) {
                    app.action(card, "Open conversation", true, () -> openRoom(candidate));
                    break;
                }
            }
            if (!alerts.isEmpty()) app.action(app.body, "Mark alerts as read", false, () ->
                    app.task(null, "Updating alerts…", () -> api.post(path("alerts/read"), active, of()),
                            result -> alerts(), this::handleFailure));
        }, this::handleFailure);
    }

    private void roomSettings() {
        JSONObject selected = room;
        String currentLane = lane;
        String endpoint = conversation(selected);
        String[] choices = {selected.optBoolean("notificationsMuted") ? "Unmute notifications" : "Mute notifications",
                selected.optString("status").equals("closed") ? "Reopen conversation" : "Close conversation",
                "Edit member and teammate settings", "Create replacement link", "Revoke member access", "Delete conversation"};
        app.choose("Conversation settings", choices, choice -> {
            switch (choice) {
                case 0 -> roomPatch(selected, of("notificationsMuted", !selected.optBoolean("notificationsMuted")));
                case 1 -> roomPatch(selected, of("status", selected.optString("status").equals("closed") ? "open" : "closed"));
                case 2 -> roomEditor(selected);
                case 3 -> app.confirm("Replace member link", "This revokes the old link and signs the member out.", "Replace",
                        () -> app.task(null, "Replacing link…", () -> api.post(endpoint + "/link", currentLane, of()),
                                result -> showLink(result.optString("link")), this::handleFailure));
                case 4 -> app.confirm("Revoke member access", "Invalidate the member link and active member sessions.", "Revoke",
                        () -> app.task(null, "Revoking access…", () -> api.post(endpoint + "/revoke", currentLane, of()),
                                result -> app.toast("Access revoked"), this::handleFailure));
                case 5 -> app.confirm("Delete conversation", "Permanently delete its messages and attachments.", "Delete",
                        () -> app.task(null, "Deleting conversation…", () -> api.requestObject("DELETE", endpoint, currentLane,
                                null), result -> inbox(), this::handleFailure));
            }
        });
    }

    private void roomPatch(JSONObject selected, JSONObject payload) {
        String currentLane = lane;
        app.task(null, "Saving conversation…", () -> {
            api.requestObject("PATCH", conversation(selected), currentLane, payload);
            return api.array(path("rooms"), currentLane);
        }, data -> {
            rooms = rows(data);
            for (JSONObject updated : rooms) if (updated.optString("id").equals(selected.optString("id"))) {
                openRoom(updated);
                return;
            }
            inbox();
        }, this::handleFailure);
    }

    private void roomEditor(JSONObject previous) {
        boolean creating = previous == null;
        String currentLane = lane;
        app.screen(creating ? "Start a conversation" : "Edit conversation",
                creating ? this::inbox : () -> openRoom(previous));
        JSONObject details = creating ? null : previous.optJSONObject("private");
        EditText name = app.field(app.body, "Member name", InputType.TYPE_CLASS_TEXT, string(details, "name"));
        EditText contact = app.field(app.body, "Contact · admin only", InputType.TYPE_CLASS_TEXT, string(details, "contact"));
        EditText notes = app.field(app.body, "Private notes · visible to assigned teammates", MULTILINE, string(details, "notes"));
        LinearLayout people = app.vertical();
        app.body.addView(people);
        List<android.widget.CheckBox> selected = new ArrayList<>();
        Button commit = app.action(app.body, creating ? "Create conversation" : "Save", true, null);
        commit.setEnabled(false);
        app.task(null, "Loading teammates…", () -> api.array(path("users"), currentLane), users -> {
            List<String> assignments = creating ? java.util.Collections.emptyList() : rows(previous.optJSONArray("agents")).stream()
                    .map(person -> person.optString("id")).collect(java.util.stream.Collectors.toList());
            for (JSONObject person : rows(users)) {
                if (!person.optString("role").equals("agent") || person.optBoolean("disabled")) continue;
                android.widget.CheckBox box = new android.widget.CheckBox(app);
                box.setText(person.optString("name"));
                box.setTextColor(app.text);
                box.setTag(person.optString("id"));
                box.setChecked(assignments.contains(person.optString("id")));
                people.addView(box);
                selected.add(box);
            }
            commit.setEnabled(true);
        }, this::handleFailure);
        commit.setOnClickListener(view -> {
            JSONArray agents = new JSONArray();
            for (android.widget.CheckBox checkbox : selected) if (checkbox.isChecked()) agents.put(checkbox.getTag());
            JSONObject values = of("name", value(name), "contact", value(contact), "notes", value(notes));
            if (creating) {
                JSONObject data = of("name", value(name), "contact", value(contact), "notes", value(notes), "agentIds", agents);
                app.task(commit, "Creating conversation…", () -> api.post(path("rooms"), currentLane, data), result -> {
                    inbox();
                    showLink(result.optString("link"));
                }, this::handleFailure);
            } else roomPatch(previous, of("private", values, "agentIds", agents));
        });
    }

    private void showLink(String link) {
        if (memberKey(link).isEmpty()) { app.notice("No private access link was returned."); return; }
        new AlertDialog.Builder(app).setTitle("Private member link")
                .setMessage("Anyone with this link can open the conversation. Share it privately.")
                .setNeutralButton("Share", (dialog, index) -> {
                    Intent send = new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, link);
                    app.startActivity(Intent.createChooser(send, "Share member link"));
                }).setPositiveButton("Copy link", (dialog, index) -> app.copy("Private support link", link, true)).show();
    }

    private void team() {
        String current = lane;
        app.screen("Your team", this::inbox);
        app.action(app.body, "Add teammate", true, () -> teammate(null));
        app.task(null, "Loading teammates…", () -> api.array(path("users"), current), data -> {
            for (JSONObject person : rows(data)) {
                LinearLayout card = app.card(app.body);
                app.addText(card, person.optString("name"), 18, app.text, true);
                app.addText(card, person.optString("username") + (person.optBoolean("disabled") ? " · Disabled" : ""), 14, app.muted, false);
                if (person.optString("role").equals("agent")) {
                    app.action(card, "Reset password", false, () -> teammate(person));
                    boolean disabled = person.optBoolean("disabled");
                    app.action(card, disabled ? "Enable access" : "Disable access", false, () -> app.confirm(
                            disabled ? "Enable teammate" : "Disable teammate",
                            disabled ? "Restore this teammate's access?" : "Sign out this teammate and suspend their access?",
                            disabled ? "Enable" : "Disable", () -> editTeammate(person, of("disabled", !disabled))));
                }
            }
        }, this::handleFailure);
    }

    private void teammate(JSONObject person) {
        app.screen(person == null ? "Add teammate" : "Reset teammate password", this::team);
        EditText name = person == null ? app.field(app.body, "Name", InputType.TYPE_CLASS_TEXT, "") : null;
        EditText username = person == null ? app.field(app.body, "Username", InputType.TYPE_CLASS_TEXT, "") : null;
        EditText password = app.field(app.body, "Password", MainActivity.passwordType(), "");
        Button save = app.action(app.body, "Save", true, null);
        save.setOnClickListener(view -> {
            String secret = password.getText().toString();
            if (secret.length() < 14 || secret.length() > 200) { app.notice("Use a password with 14–200 characters."); return; }
            if (person == null) {
                JSONObject data = of("name", value(name), "username", value(username), "password", secret);
                String current = lane;
                app.task(save, "Saving teammate…", () -> api.post(path("users"), current, data),
                        result -> team(), this::handleFailure);
            } else editTeammate(person, of("password", secret));
        });
    }

    private void editTeammate(JSONObject person, JSONObject update) {
        String current = lane;
        String path = path("users/" + Api.encode(person.optString("id")));
        app.task(null, "Saving teammate…", () -> api.requestObject("PATCH", path, current, update),
                result -> team(), this::handleFailure);
    }

    private boolean admin() { return user != null && user.optString("role").equals("admin"); }
    private boolean member() { return user != null && user.optString("role").equals("client"); }
    private static String path(String endpoint) { return Api.SUPPORT + endpoint; }
    private static String conversation(JSONObject room) { return path("rooms/" + Api.encode(room.optString("id"))); }

    private static String name(JSONObject room) {
        String name = string(room.optJSONObject("private"), "name");
        if (name.trim().isEmpty()) name = string(room.optJSONObject("client"), "name");
        return name.trim().isEmpty() ? room.optString("code", "Member") : name;
    }

    private static TextWatcher onChange(Runnable changed) {
        return new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence text, int start, int before, int count) { changed.run(); }
            @Override public void afterTextChanged(Editable value) {}
        };
    }
}
