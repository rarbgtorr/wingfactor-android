package net.wingfactor.app;

import android.app.AlertDialog;
import android.content.Intent;
import android.media.MediaRecorder;
import android.net.Uri;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.widget.HorizontalScrollView;
import android.widget.ImageButton;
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
    private static final DateTimeFormatter MESSAGE_TIME = DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH)
            .withZone(ZoneId.systemDefault());
    private static final DateTimeFormatter MESSAGE_DAY = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH)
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
    private LinearLayout attachmentPreview;
    private TextView attachmentName;
    private ImageButton send;
    private Button olderButton;
    private ImageButton record;
    private MediaRecorder recorder;
    private java.io.File recordingFile;
    private long recordingStarted;
    private Attachment attachment;
    private String uploadedId;
    private String sendNonce;
    private String sendSignature;
    private int filter;
    private String searchQuery = "";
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
        LinearLayout welcome = app.card(app.body);
        app.addText(welcome, "WingFactor Support", 27, app.text, true);
        app.addText(welcome, "Open the private link you received or sign in as a staff member.", 16, app.muted, false);
        app.action(welcome, "Open member conversation", true, () -> boot(Api.CHAT_MEMBER));
        app.action(welcome, "Staff sign-in", false, () -> boot(Api.CHAT_STAFF));
    }

    void destroy() {
        NativePush.visible(null);
        stopRecording(false);
        realtime.stop();
        calls.close();
    }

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
        searchQuery = "";
        filter = 0;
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
                    JSONObject selected = rooms.stream().filter(item -> item.optString("id").equals(target))
                            .findFirst().orElse(null);
                    if (selected != null) openRoom(selected);
                    else inbox();
                }
                offerNotifications();
            }, this::handleFailure);
        } else {
            inbox();
            offerNotifications();
        }
    }

    private void inbox() {
        stopRecording(false);
        if (room != null) activity(false, false);
        NativePush.visible(null);
        room = null;
        loading = false;
        LinearLayout header = app.screen("Chats", null, null, false);
        visibleGeneration = app.generation();
        header.addView(app.icon(R.drawable.ui_bell, "Support alerts", false, this::alerts));
        if (admin()) header.addView(app.icon(R.drawable.ui_plus, "New conversation", false, () -> roomEditor(null)));
        header.addView(app.icon(R.drawable.ui_more, "Workspace menu", false, this::workspaceMenu));
        searchInput = new EditText(app);
        searchInput.setTextColor(app.text);
        searchInput.setHintTextColor(app.muted);
        searchInput.setTextSize(16);
        searchInput.setSingleLine(true);
        searchInput.setHint("Search conversations");
        searchInput.setText(searchQuery);
        searchInput.setInputType(InputType.TYPE_CLASS_TEXT);
        searchInput.setBackground(app.shape(app.surface, app.border, 24));
        searchInput.setPadding(app.dp(14), 0, app.dp(12), 0);
        var searchIcon = app.getDrawable(R.drawable.ui_search).mutate();
        searchIcon.setTint(app.muted);
        searchInput.setCompoundDrawablesRelativeWithIntrinsicBounds(searchIcon, null, null, null);
        searchInput.setCompoundDrawablePadding(app.dp(8));
        app.body.addView(searchInput, new LinearLayout.LayoutParams(-1, app.dp(48)));
        searchInput.addTextChangedListener(onChange(() -> {
            searchQuery = searchInput.getText().toString();
            renderRooms();
        }));
        HorizontalScrollView filterScroll = new HorizontalScrollView(app);
        filterScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout filters = app.horizontal();
        filterScroll.addView(filters);
        app.body.addView(filterScroll);
        for (int index = 0; index < FILTERS.length; index++) {
            int option = index;
            Button chip = app.button(FILTERS[index], index == filter, null);
            chip.setSelected(index == filter);
            chip.setTextSize(13);
            var size = new LinearLayout.LayoutParams(-2, -2);
            size.setMargins(0, app.dp(7), app.dp(5), app.dp(4));
            filters.addView(chip, size);
            chip.setOnClickListener(view -> {
                filter = option;
                for (int i = 0; i < filters.getChildCount(); i++) {
                    Button item = (Button) filters.getChildAt(i);
                    boolean active = i == filter;
                    item.setSelected(active);
                    item.setTextColor(active ? app.onAccent : app.accent);
                    item.setBackground(new android.graphics.drawable.RippleDrawable(
                            android.content.res.ColorStateList.valueOf(0x2621634F),
                            app.shape(active ? app.accent : app.surface, active ? 0 : app.border, 24), null));
                }
                renderRooms();
            });
            chip.setBackground(new android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(0x2621634F),
                    app.shape(index == filter ? app.accent : app.surface, index == filter ? 0 : app.border, 24), null));
        }
        if (filter >= 3) filterScroll.post(() -> filterScroll.scrollTo(filters.getWidth(), 0));
        if (admin()) app.bottomNav(false, () -> {}, dashboard::open);
        roomList = app.vertical();
        app.body.addView(roomList);
        renderRooms();
        queue(0);
    }

    private void workspaceMenu() {
        if (admin()) {
            String[] labels = {"Device notifications", "Your team", "Refresh chats", "Change password", "Sign out"};
            Runnable[] actions = {this::notifications, this::team, () -> queue(0), this::password, this::logout};
            app.choose("Workspace", labels, choice -> actions[choice].run());
        } else {
            String[] labels = {"Device notifications", "Refresh chats", "Change password", "Sign out"};
            Runnable[] actions = {this::notifications, () -> queue(0), this::password, this::logout};
            app.choose("Workspace", labels, choice -> actions[choice].run());
        }
    }

    private void renderRooms() {
        if (roomList == null) return;
        roomList.removeAllViews();
        String query = value(searchInput).toLowerCase(Locale.ROOT);
        List<JSONObject> sorted = new ArrayList<>(rooms);
        sorted.sort((first, second) -> Long.compare(lastRoomActivity(second), lastRoomActivity(first)));
        for (JSONObject item : sorted) {
            boolean closed = item.optString("status").equals("closed");
            if (filter == 3 ? !closed : closed) continue;
            if (filter == 0 && item.optInt("unread") == 0 && string(item, "waitingSince").isEmpty()) continue;
            if (filter == 1 && item.optInt("unread") == 0) continue;
            if (filter == 2 && string(item, "waitingSince").isEmpty()) continue;
            String contact = string(item.optJSONObject("private"), "contact");
            String name = name(item);
            if (!(name + " " + item.optString("code") + " " + contact).toLowerCase(Locale.ROOT).contains(query)) continue;
            addRoomRow(item, name, closed);
        }
        if (roomList.getChildCount() == 0) {
            app.addText(roomList, "No chats in this view.", 16, app.muted, false);
        }
    }

    private long lastRoomActivity(JSONObject item) {
        JSONObject last = item.optJSONObject("last");
        return last == null ? item.optLong("created_at") : last.optLong("created_at", item.optLong("created_at"));
    }

    private void addRoomRow(JSONObject item, String title, boolean closed) {
        LinearLayout row = app.horizontal();
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(app.dp(12), app.dp(10), app.dp(12), app.dp(10));
        row.setMinimumHeight(app.dp(76));
        row.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x2621634F), app.shape(app.surface, 0, 14), null));
        var rowSize = new LinearLayout.LayoutParams(-1, -2);
        rowSize.bottomMargin = app.dp(5);
        roomList.addView(row, rowSize);
        row.addView(app.avatar(title), new LinearLayout.LayoutParams(app.dp(44), app.dp(44)));
        LinearLayout detail = app.vertical();
        detail.setPadding(app.dp(11), 0, app.dp(8), 0);
        row.addView(detail, new LinearLayout.LayoutParams(0, -2, 1));
        TextView name = app.text(title, 16, app.text, true);
        name.setMaxLines(1);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        detail.addView(name);
        JSONObject last = item.optJSONObject("last");
        String preview = string(last, "body");
        if (preview.trim().isEmpty()) preview = last == null ? "No messages yet" : "Attachment";
        TextView message = app.text(preview, 14, app.muted, false);
        message.setMaxLines(1);
        message.setEllipsize(android.text.TextUtils.TruncateAt.END);
        detail.addView(message);
        String state = closed ? "Closed" : !string(item, "waitingSince").isEmpty() ? "Awaiting reply" : "";
        if (item.optBoolean("notificationsMuted")) state = state.isEmpty() ? "Muted" : state + " · Muted";
        if (!state.isEmpty()) detail.addView(app.text(state, 12, app.gold, true));
        LinearLayout meta = app.vertical();
        meta.setGravity(Gravity.END);
        row.addView(meta);
        long timestamp = lastRoomActivity(item);
        if (timestamp > 0) meta.addView(app.text(TIME.format(Instant.ofEpochMilli(timestamp)), 11, app.muted, false));
        int unread = item.optInt("unread");
        if (unread > 0) {
            TextView count = app.text(unread > 99 ? "99+" : Integer.toString(unread), 12, app.onAccent, true);
            count.setContentDescription(unread + " unread messages");
            count.setGravity(Gravity.CENTER);
            count.setMinWidth(app.dp(23));
            count.setMinHeight(app.dp(23));
            count.setPadding(app.dp(4), 0, app.dp(4), 0);
            count.setBackground(app.shape(app.accent, 0, 14));
            meta.addView(count);
        }
        row.setFocusable(true);
        row.setOnClickListener(view -> openRoom(item));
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
        String title = member() ? "WingFactor Support" : name(item);
        LinearLayout header = app.screen(title, member() ? null : this::inbox,
                member() ? app.logo() : app.avatar(title), true);
        visibleGeneration = app.generation();
        if (!closed) {
            header.addView(app.icon(R.drawable.ui_phone, "Voice call", false, () -> startCall(item, false)));
            header.addView(app.icon(R.drawable.ui_video, "Video call", false, () -> startCall(item, true)));
        }
        header.addView(app.icon(R.drawable.ui_more, "Chat menu", false, this::chatMenu));
        if (closed) {
            TextView closedLabel = app.text("This conversation is closed.", 14, app.muted, true);
            closedLabel.setGravity(Gravity.CENTER);
            closedLabel.setPadding(0, app.dp(12), 0, app.dp(12));
            app.footer(closedLabel);
        }
        olderButton = app.button("Load earlier messages", false, this::loadOlder);
        var olderSize = new LinearLayout.LayoutParams(-2, -2);
        olderSize.gravity = Gravity.CENTER_HORIZONTAL;
        app.body.addView(olderButton, olderSize);
        olderButton.setVisibility(View.GONE);
        messages = app.vertical();
        app.body.addView(messages);
        typingText = null;
        if (!closed) compose();
        activity(true, false);
        queue(0);
    }

    private void startCall(JSONObject item, boolean video) {
        if (recorder != null) app.notice("Finish the voice note before calling.");
        else calls.start(item.optString("id"), video);
    }

    private void chatMenu() {
        List<String> labels = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();
        if (admin()) {
            labels.add("Conversation settings");
            actions.add(this::roomSettings);
        }
        String notes = member() ? "" : string(room.optJSONObject(admin() ? "private" : "client"), "notes");
        if (!notes.trim().isEmpty()) {
            labels.add("Support notes");
            actions.add(() -> new AlertDialog.Builder(app).setTitle("Support notes").setMessage(notes)
                    .setPositiveButton("Done", null).show());
        }
        labels.add("Device notifications");
        actions.add(this::notifications);
        if (member()) {
            labels.add("Sign out");
            actions.add(this::logout);
        }
        app.choose("Chat menu", labels.toArray(new String[0]), choice -> actions.get(choice).run());
    }

    private void compose() {
        LinearLayout footer = app.vertical();
        footer.setPadding(app.dp(7), app.dp(4), app.dp(7), app.dp(7));
        footer.setBackgroundColor(app.chatBackground);
        typingText = app.addText(footer, "", 13, app.accent, false);
        typingText.setPadding(app.dp(11), 0, 0, app.dp(5));
        typingText.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        typingText.setVisibility(View.GONE);
        attachmentPreview = app.horizontal();
        attachmentPreview.setGravity(Gravity.CENTER_VERTICAL);
        attachmentPreview.setBackground(app.shape(app.surface, 0, 16));
        attachmentPreview.setPadding(app.dp(12), 0, 0, 0);
        attachmentName = app.text("", 14, app.text, false);
        attachmentName.setMaxLines(2);
        attachmentName.setEllipsize(android.text.TextUtils.TruncateAt.END);
        attachmentPreview.addView(attachmentName, new LinearLayout.LayoutParams(0, -2, 1));
        attachmentPreview.addView(app.icon(R.drawable.ui_close, "Remove attachment", false, () -> {
            if (send.isEnabled()) setAttachment(null);
        }));
        var previewSize = new LinearLayout.LayoutParams(-1, -2);
        previewSize.bottomMargin = app.dp(5);
        footer.addView(attachmentPreview, previewSize);
        attachmentPreview.setVisibility(View.GONE);

        LinearLayout bar = app.horizontal();
        bar.setGravity(Gravity.BOTTOM);
        footer.addView(bar);
        LinearLayout field = app.horizontal();
        field.setGravity(Gravity.BOTTOM);
        field.setBackground(app.shape(app.surface, 0, 26));
        var fieldSize = new LinearLayout.LayoutParams(0, -2, 1);
        fieldSize.rightMargin = app.dp(5);
        bar.addView(field, fieldSize);
        field.addView(app.icon(R.drawable.ui_smile, "Choose emoji", false, this::emojiPicker));
        composer = new EditText(app);
        composer.setTextSize(16);
        composer.setTextColor(app.text);
        composer.setHintTextColor(app.muted);
        composer.setHint("Message");
        composer.setInputType(MULTILINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        composer.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(10_000)});
        composer.setMaxLines(4);
        composer.setMinHeight(app.dp(48));
        composer.setGravity(Gravity.CENTER_VERTICAL);
        composer.setPadding(0, app.dp(8), 0, app.dp(8));
        composer.setBackground(null);
        field.addView(composer, new LinearLayout.LayoutParams(0, -2, 1));
        field.addView(app.icon(R.drawable.ui_clip, "Attach a file", false, () -> {
            if (send.isEnabled()) {
                app.pick(new String[]{"*/*"}, 1, MAX_ATTACHMENT, result -> setAttachment(result.get(0)));
            }
        }));
        field.addView(app.icon(R.drawable.ui_camera, "Take a photo", false, () -> {
            if (send.isEnabled() && recorder == null) {
                app.capture(photo -> {
                    setAttachment(photo);
                    send();
                });
            }
        }));
        record = app.icon(R.drawable.ui_mic, "Record a voice note", true, () -> {
            if (recorder != null) stopRecording(true);
            else if (calls.active()) app.notice("Finish the call before recording.");
            else app.mediaPermission(false, this::startRecording, () -> app.notice("Allow microphone access to record."));
        });
        bar.addView(record);
        send = app.icon(R.drawable.ui_send, "Send message", true, this::send);
        bar.addView(send);
        updateComposer();
        composer.addTextChangedListener(onChange(() -> {
            updateComposer();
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

    private void emojiPicker() {
        android.widget.GridLayout grid = new android.widget.GridLayout(app);
        grid.setColumnCount(4);
        grid.setPadding(app.dp(12), app.dp(5), app.dp(12), app.dp(8));
        AlertDialog picker = new AlertDialog.Builder(app).setTitle("Choose emoji")
                .setView(grid).setNegativeButton("Cancel", null).create();
        for (String emoji : EMOJI) {
            Button button = app.button(emoji, false, () -> {
                int start = Math.max(0, composer.getSelectionStart());
                int end = Math.max(0, composer.getSelectionEnd());
                composer.getText().replace(Math.min(start, end), Math.max(start, end), emoji);
                picker.dismiss();
            });
            button.setTextSize(23);
            var width = new android.widget.GridLayout.LayoutParams(
                    android.widget.GridLayout.spec(android.widget.GridLayout.UNDEFINED),
                    android.widget.GridLayout.spec(android.widget.GridLayout.UNDEFINED, 1f));
            width.width = 0;
            width.setMargins(app.dp(3), app.dp(3), app.dp(3), app.dp(3));
            grid.addView(button, width);
        }
        picker.show();
    }

    private void updateComposer() {
        boolean recording = recorder != null;
        boolean canSend = !recording && (attachment != null || !value(composer).isEmpty());
        send.setVisibility(canSend ? View.VISIBLE : View.GONE);
        record.setVisibility(canSend ? View.GONE : View.VISIBLE);
        record.setImageResource(recording ? R.drawable.ui_stop : R.drawable.ui_mic);
        String label = recording ? "Stop voice recording" : "Record a voice note";
        record.setContentDescription(label);
        record.setTooltipText(label);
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
            updateComposer();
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
        if (record != null) updateComposer();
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
        attachmentName.setText(file == null ? "" : file.name);
        attachmentPreview.setVisibility(file == null ? View.GONE : View.VISIBLE);
        updateComposer();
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
        String previousSender = "";
        String previousDay = "";
        for (JSONObject row : combined.values()) {
            String sender = row.optString("sender_id", row.optString("sender"));
            long created = row.optLong("created_at");
            String day = created > 0 ? MESSAGE_DAY.format(Instant.ofEpochMilli(created)) : "";
            if (!day.equals(previousDay) && !day.isEmpty()) dayDivider(day);
            messageBubble(row, !sender.equals(previousSender) || !day.equals(previousDay));
            previousSender = sender;
            previousDay = day;
        }
        if (latest && (first || nearEnd)) {
            var currentScroll = app.scroll;
            currentScroll.post(() -> currentScroll.scrollTo(0, currentScroll.getChildAt(0).getHeight()));
        }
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

    private void dayDivider(String day) {
        TextView label = app.text(day, 12, app.muted, true);
        label.setPadding(app.dp(10), app.dp(4), app.dp(10), app.dp(4));
        label.setBackground(app.shape(app.surface, 0, 10));
        var size = new LinearLayout.LayoutParams(-2, -2);
        size.gravity = Gravity.CENTER_HORIZONTAL;
        size.setMargins(0, app.dp(8), 0, app.dp(6));
        messages.addView(label, size);
    }

    private void messageBubble(JSONObject row, boolean showSender) {
        boolean own = row.optBoolean("own");
        if ("system".equals(row.optString("sender_role"))) {
            String systemText = string(row, "body");
            if (!systemText.trim().isEmpty()) dayDivider(systemText);
            return;
        }
        LinearLayout bubble = app.vertical();
        bubble.setPadding(app.dp(10), app.dp(5), app.dp(10), app.dp(5));
        var background = app.shape(own ? app.outgoing : app.surface, 0, 12);
        float normal = app.dp(12);
        float corner = app.dp(4);
        background.setCornerRadii(new float[]{showSender && !own ? corner : normal, showSender && !own ? corner : normal,
                showSender && own ? corner : normal, showSender && own ? corner : normal, normal, normal, normal, normal});
        bubble.setBackground(background);
        var size = new LinearLayout.LayoutParams(-2, -2);
        size.gravity = own ? Gravity.END : Gravity.START;
        int inset = app.dp(38);
        size.setMargins(own ? inset : 0, app.dp(showSender ? 7 : 2), own ? 0 : inset, 0);
        messages.addView(bubble, size);
        String sender = row.optString("sender", "WingFactor Support");
        if (showSender && !own) app.addText(bubble, sender, 13, app.accent, true);
        boolean deleted = row.optLong("deleted_at") > 0 || !string(row, "deleted_at").isEmpty();
        String body = deleted ? (row.optBoolean("deleted_by_me") ? "You deleted this message" : "This message was deleted")
                : string(row, "body");
        TextView value = app.text(body, 16, deleted ? app.muted : app.text, false);
        if (!body.isEmpty()) bubble.addView(value);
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
        String time = created > 0 ? MESSAGE_TIME.format(Instant.ofEpochMilli(created)) : "";
        String delivery = own ? row.optString("delivery") : "";
        String receiptMark = switch (delivery) {
            case "read", "delivered" -> "  ✓✓";
            case "sent" -> "  ✓";
            default -> "";
        };
        TextView metadata = app.text(time + receiptMark, 11, "read".equals(delivery) ? app.receipt : app.muted, false);
        metadata.setGravity(Gravity.END);
        metadata.setPadding(0, app.dp(2), 0, 0);
        if (!receiptMark.isEmpty()) metadata.setContentDescription(time + ", " + delivery);
        bubble.addView(metadata, new LinearLayout.LayoutParams(-1, -2));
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

    private void offerNotifications() {
        if (!app.foreground() || !NativePush.configured(app) || NativePush.registered(app.vault)) return;
        var preferences = app.getPreferences(android.content.Context.MODE_PRIVATE);
        if (preferences.getBoolean("notificationsOffered", false)) return;
        preferences.edit().putBoolean("notificationsOffered", true).apply();
        new AlertDialog.Builder(app).setTitle("Get support alerts")
                .setMessage("Allow device notifications for new messages and incoming calls when WingFactor is closed.")
                .setNegativeButton("Later", null).setPositiveButton("Enable", (dialog, choice) -> enableNotifications())
                .show();
    }

    private void notifications() {
        if (!NativePush.configured(app)) {
            app.notice("This build has no Firebase notification configuration.");
            return;
        }
        if (!NativePush.allowed(app) || !NativePush.registered(app.vault)) {
            app.choose("Device notifications", new String[]{"Enable notifications", "Android notification settings"},
                    choice -> {
                        if (choice == 0) enableNotifications();
                        else openNotificationSettings();
                    });
            return;
        }
        app.choose("Device notifications", new String[]{"Send a test alert", "Android notification settings"}, choice -> {
            if (choice == 1) {
                openNotificationSettings();
                return;
            }
            long screen = app.generation();
            app.notice("Sending test alert…");
            NativePush.test(app, lane, () -> {
                if (screen == app.generation()) app.notice("Test alert queued. Check the Android notification shade.");
            }, failure -> {
                if (screen == app.generation()) app.problem(failure);
            });
        });
    }

    private void enableNotifications() {
        long screen = app.generation();
        app.notificationPermission(() -> {
            if (screen != app.generation()) return;
            app.notice("Registering this device…");
            NativePush.register(app, lane, () -> {
                if (screen != app.generation()) return;
                app.notice("");
                app.toast("Notifications enabled.");
            }, failure -> {
                if (screen == app.generation()) app.problem(failure);
            });
        });
    }

    private void openNotificationSettings() {
        Intent settings = new Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, app.getPackageName());
        app.startActivity(settings);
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
