package net.wingfactor.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

public final class MainActivity extends Activity {
    private static final int SELECT_FILES = 10;
    private static final int CAPTURE_PHOTO = 11;
    private static final int CALL_PERMISSION = 12;
    private static final int NOTIFICATION_PERMISSION = 13;
    final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService workers = Executors.newFixedThreadPool(3);
    Api api;
    SessionVault vault;
    ChatScreens chat;
    int background, surface, text, muted, accent, onAccent, border;
    int chatBackground, outgoing, selected, gold, receipt;
    LinearLayout body;
    ScrollView scroll;
    private LinearLayout root;
    private TextView status;
    private Runnable goBack;
    private Picker picker;
    private Capture capture;
    private Runnable permissionCallback;
    private Runnable permissionDenied;
    private Runnable notificationPermission;
    private long generation;
    private boolean foreground;

    private record Capture(long generation, Uri uri, java.io.File file, Consumer<Attachment> receive) {}

    private record Picker(long generation, int maxBytes, int maxFiles, Consumer<List<Attachment>> receive) {}

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            setRecentsScreenshotEnabled(false);
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::goBack);
        }
        boolean dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        background = Color.parseColor(dark ? "#11201D" : "#F7F8F4");
        surface = Color.parseColor(dark ? "#1C302A" : "#FFFFFF");
        text = Color.parseColor(dark ? "#ECF4EE" : "#162F28");
        muted = Color.parseColor(dark ? "#B4C8BE" : "#50675D");
        accent = Color.parseColor(dark ? "#92D5B9" : "#21634F");
        onAccent = Color.parseColor(dark ? "#122F2C" : "#FFFFFF");
        border = Color.parseColor(dark ? "#365047" : "#DCE7DE");
        chatBackground = Color.parseColor(dark ? "#101D19" : "#EAE6DF");
        outgoing = Color.parseColor(dark ? "#244C3D" : "#DDEEE0");
        selected = Color.parseColor(dark ? "#2B493E" : "#E5EFE7");
        gold = Color.parseColor(dark ? "#E6AE72" : "#845222");
        receipt = Color.parseColor(dark ? "#8CCDF0" : "#11628A");
        if (android.os.Build.VERSION.SDK_INT >= 30) configureBars(dark);
        else getWindow().getDecorView().setSystemUiVisibility(dark ? 0
                : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        vault = new SessionVault(this);
        api = new Api(vault);
        chat = new ChatScreens(this);
        if (!openLink(getIntent()) && !openNotification(getIntent())) chat.restore();
    }

    @android.annotation.TargetApi(30)
    private void configureBars(boolean dark) {
        getWindow().setDecorFitsSystemWindows(false);
        getWindow().getInsetsController().setSystemBarsAppearance(
                dark ? 0 : android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
                android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (!openLink(intent)) openNotification(intent);
    }

    @Override protected void onStart() {
        super.onStart();
        foreground = true;
        if (chat != null) chat.resumed();
    }

    @Override protected void onStop() {
        foreground = false;
        if (chat != null) chat.paused();
        super.onStop();
    }

    @Override protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (chat != null) chat.destroy();
        workers.shutdownNow();
        if (capture != null) capture.file.delete();
        super.onDestroy();
    }

    private boolean openLink(Intent intent) {
        if (intent == null || !Intent.ACTION_VIEW.equals(intent.getAction())) return false;
        Uri uri = intent.getData();
        if (uri == null || !"https".equals(uri.getScheme()) || !"wingfactor.net".equals(uri.getHost())
                || uri.getUserInfo() != null || (uri.getPort() != -1 && uri.getPort() != 443)
                || uri.getPath() == null || !uri.getPath().matches("/support/c/[A-Za-z0-9_-]{10,100}")) return false;
        chat.link(uri.toString());
        intent.setData(null);
        return true;
    }

    @Override public boolean onKeyUp(int keyCode, android.view.KeyEvent event) {
        if (android.os.Build.VERSION.SDK_INT < 33 && keyCode == android.view.KeyEvent.KEYCODE_BACK) {
            goBack();
            return true;
        }
        return super.onKeyUp(keyCode, event);
    }

    private void goBack() {
        if (goBack == null) finish();
        else goBack.run();
    }

    void screen(String title, Runnable back) {
        screen(title, back, null, false);
    }

    LinearLayout screen(String title, Runnable back, View avatar, boolean conversation) {
        generation++;
        this.goBack = back;
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setBackgroundColor(background);
        root = container;
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                var safe = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            }
            return insets;
        });
        LinearLayout header = horizontal();
        header.setPadding(dp(8), dp(5), dp(8), dp(5));
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setBackgroundColor(surface);
        if (back != null) header.addView(icon(R.drawable.ui_back, "Back", false, back));
        else header.setPadding(dp(16), dp(5), dp(8), dp(5));
        if (avatar != null) {
            LinearLayout.LayoutParams avatarSize = new LinearLayout.LayoutParams(dp(36), dp(36));
            avatarSize.rightMargin = dp(9);
            header.addView(avatar, avatarSize);
        } else if (back == null) {
            LinearLayout.LayoutParams logoSize = new LinearLayout.LayoutParams(dp(38), dp(38));
            logoSize.rightMargin = dp(11);
            header.addView(logo(), logoSize);
        }
        TextView heading = text(title, conversation ? 17 : 22, text, true);
        heading.setMaxLines(2);
        heading.setEllipsize(android.text.TextUtils.TruncateAt.END);
        heading.setGravity(Gravity.CENTER_VERTICAL);
        heading.setMinHeight(dp(48));
        if (android.os.Build.VERSION.SDK_INT >= 28) heading.setAccessibilityHeading(true);
        header.addView(heading, new LinearLayout.LayoutParams(0, -2, 1));
        root.addView(header);
        status = text("", 14, accent, true);
        status.setPadding(dp(20), dp(5), dp(20), dp(5));
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        status.setVisibility(View.GONE);
        root.addView(status);
        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        scroll.setBackgroundColor(conversation ? chatBackground : background);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        body = vertical();
        body.setPadding(dp(conversation ? 12 : 16), dp(12), dp(conversation ? 12 : 16), dp(16));
        body.setFocusableInTouchMode(true);
        scroll.addView(body, new ScrollView.LayoutParams(-1, -2));
        setContentView(root);
        body.requestFocus();
        root.requestApplyInsets();
        return header;
    }

    void footer(View view) {
        root.addView(view);
    }

    private boolean openNotification(Intent intent) {
        if (intent == null || !NativePush.OPEN.equals(intent.getAction())) return false;
        String binding = intent.getStringExtra(NativePush.BINDING);
        if (binding == null || !binding.equals(vault.get(NativePush.BINDING))) return false;
        String room = intent.getStringExtra(NativePush.ROOM);
        NativePush.visible(null);
        chat.restoreForNotification(room);
        intent.setAction(null);
        intent.setData(null);
        intent.removeExtra(NativePush.BINDING);
        intent.removeExtra(NativePush.ROOM);
        return true;
    }

    boolean foreground() { return foreground; }
    long generation() { return generation; }

    <T> void task(View control, String pending, Callable<T> work, Consumer<T> success) {
        task(control, pending, work, success, this::problem);
    }

    <T> void task(View control, String pending, Callable<T> work, Consumer<T> success, Consumer<Exception> failed) {
        long version = generation;
        if (control != null) control.setEnabled(false);
        if (!pending.isEmpty()) notice(pending);
        workers.execute(() -> {
            try {
                T result = work.call();
                handler.post(() -> {
                    if (isDestroyed() || version != generation) return;
                    if (control != null) control.setEnabled(true);
                    if (!pending.isEmpty()) notice("");
                    success.accept(result);
                });
            } catch (Exception error) {
                handler.post(() -> {
                    if (isDestroyed() || version != generation) return;
                    if (control != null) control.setEnabled(true);
                    failed.accept(error);
                });
            }
        });
    }

    void problem(Exception failure) {
        String message = failure instanceof Api.Failure || failure instanceof IllegalArgumentException
                || failure.getClass() == IOException.class ? failure.getMessage() : null;
        notice(message == null || message.trim().isEmpty() ? "Something went wrong. Check your connection and try again." : message);
    }

    void notice(String message) {
        status.setText(message);
        status.setVisibility(message.isEmpty() ? View.GONE : View.VISIBLE);
    }

    void toast(String string) { Toast.makeText(this, string, Toast.LENGTH_SHORT).show(); }

    void choose(String title, String[] values, Consumer<Integer> choice) {
        new AlertDialog.Builder(this).setTitle(title).setItems(values, (dialog, index) -> choice.accept(index))
                .setNegativeButton("Cancel", null).show();
    }

    void confirm(String title, String message, String okay, Runnable task) {
        new AlertDialog.Builder(this).setTitle(title).setMessage(message).setNegativeButton("Back", null)
                .setPositiveButton(okay, (dialog, index) -> task.run()).show();
    }

    void pick(String[] types, int maxFiles, int maxBytes, Consumer<List<Attachment>> result) {
        if (picker != null) return;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType(types.length == 1 ? types[0] : "*/*");
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        if (types.length > 1) intent.putExtra(Intent.EXTRA_MIME_TYPES, types);
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, maxFiles > 1);
        try {
            picker = new Picker(generation, maxBytes, maxFiles, result);
            startActivityForResult(intent, SELECT_FILES);
        } catch (ActivityNotFoundException unavailable) {
            picker = null;
            notice("A document picker is unavailable on this device.");
        }
    }

    void notificationPermission(Runnable allowed) {
        if (android.os.Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            notificationPermission = allowed;
            requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, NOTIFICATION_PERMISSION);
        } else allowed.run();
    }

    void mediaPermission(boolean video, Runnable allowed, Runnable denied) {
        String[] permissions = video
                ? new String[]{android.Manifest.permission.RECORD_AUDIO, android.Manifest.permission.CAMERA}
                : new String[]{android.Manifest.permission.RECORD_AUDIO};
        requestMediaPermissions(permissions, allowed, denied);
    }

    private void requestMediaPermissions(String[] permissions, Runnable allowed, Runnable denied) {
        if (permissionCallback != null) return;
        List<String> missing = new ArrayList<>();
        for (String permission : permissions) {
            if (checkSelfPermission(permission) != android.content.pm.PackageManager.PERMISSION_GRANTED) missing.add(permission);
        }
        if (missing.isEmpty()) {
            allowed.run();
            return;
        }
        permissionCallback = allowed;
        permissionDenied = denied;
        requestPermissions(missing.toArray(new String[0]), CALL_PERMISSION);
    }

    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (code == NOTIFICATION_PERMISSION) {
            Runnable callback = notificationPermission;
            notificationPermission = null;
            if (callback != null && results.length == 1
                    && results[0] == android.content.pm.PackageManager.PERMISSION_GRANTED) callback.run();
            else notice("Allow notifications in Android settings to receive alerts.");
            return;
        }
        if (code != CALL_PERMISSION || permissionCallback == null) return;
        Runnable allowed = permissionCallback;
        Runnable denied = permissionDenied;
        permissionCallback = null;
        permissionDenied = null;
        for (int result : results) {
            if (result != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                denied.run();
                return;
            }
        }
        if (results.length == 0) denied.run(); else allowed.run();
    }

    void capture(Consumer<Attachment> result) {
        requestMediaPermissions(new String[]{android.Manifest.permission.CAMERA}, () -> launchCamera(result),
                () -> notice("Allow camera access to take a photo."));
    }

    private void launchCamera(Consumer<Attachment> result) {
        if (capture != null) return;
        String name = java.util.UUID.randomUUID() + ".jpg";
        java.io.File directory = CaptureProvider.directory(this);
        if (!directory.isDirectory() && !directory.mkdirs()) {
            notice("The camera file could not be prepared.");
            return;
        }
        java.io.File file = new java.io.File(directory, name);
        Uri uri = Uri.parse("content://net.wingfactor.app.capture/" + name);
        Intent intent = new Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE)
                .putExtra(android.provider.MediaStore.EXTRA_OUTPUT, uri)
                .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        intent.setClipData(ClipData.newRawUri("Photo", uri));
        try {
            capture = new Capture(generation, uri, file, result);
            startActivityForResult(intent, CAPTURE_PHOTO);
        } catch (ActivityNotFoundException unavailable) {
            capture = null;
            file.delete();
            notice("A camera app is unavailable on this device.");
        }
    }

    @Override protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (code == CAPTURE_PHOTO) {
            Capture photo = capture;
            capture = null;
            if (photo == null) return;
            revokeUriPermission(photo.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            if (result != RESULT_OK || photo.generation != generation) {
                photo.file.delete();
                return;
            }
            task(null, "Reading photo…", () -> {
                try (InputStream stream = new java.io.FileInputStream(photo.file)) {
                    byte[] bytes = Api.read(stream, 25 * 1024 * 1024);
                    if (bytes.length == 0) throw new IOException("The camera returned an empty photo.");
                    return new Attachment("Photo-" + java.time.LocalDate.now() + ".jpg", "image/jpeg", bytes);
                } finally { photo.file.delete(); }
            }, photo.receive);
            return;
        }
        if (code != SELECT_FILES) return;
        Picker current = picker;
        picker = null;
        if (current == null || current.generation != generation || result != RESULT_OK || data == null) return;
        List<Uri> uris = new ArrayList<>();
        if (data.getClipData() != null) {
            for (int i = 0; i < data.getClipData().getItemCount(); i++) uris.add(data.getClipData().getItemAt(i).getUri());
        } else if (data.getData() != null) uris.add(data.getData());
        if (uris.isEmpty() || uris.size() > current.maxFiles) {
            notice("Choose up to " + current.maxFiles + (current.maxFiles == 1 ? " file." : " files."));
            return;
        }
        task(null, "Reading selected files…", () -> {
            List<Attachment> attachments = new ArrayList<>();
            for (Uri uri : uris) attachments.add(readAttachment(uri, current.maxBytes));
            return attachments;
        }, current.receive);
    }

    private Attachment readAttachment(Uri uri, int maxBytes) throws IOException {
        if (uri == null || !"content".equals(uri.getScheme())) throw new IOException("Choose a file from the document picker.");
        String name = "Attachment";
        try (Cursor cursor = getContentResolver().query(uri,
                new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                if (cursor.getString(0) != null) name = cursor.getString(0);
                if (!cursor.isNull(1) && cursor.getLong(1) > maxBytes) throw new IOException("A selected file exceeds the size limit.");
            }
        }
        name = name.replaceAll("[\\p{Cntrl}/\\\\]", "_");
        if (name.length() > 180) throw new IOException("Use a shorter attachment filename.");
        String type = getContentResolver().getType(uri);
        try (InputStream input = getContentResolver().openInputStream(uri)) {
            if (input == null) throw new IOException("The selected file could not be opened.");
            byte[] data = Api.read(input, maxBytes);
            if (data.length == 0) throw new IOException("The selected file is empty.");
            return new Attachment(name, type != null && type.matches("[a-zA-Z0-9.+-]+/[a-zA-Z0-9.+-]+")
                    ? type : "application/octet-stream", data);
        }
    }

    void external(String value) {
        Uri uri = Uri.parse(value);
        if (!"https".equals(uri.getScheme()) || uri.getUserInfo() != null) return;
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, uri));
        } catch (ActivityNotFoundException ignored) {
            notice("A browser is unavailable.");
        }
    }

    void copy(String label, String value, boolean sensitive) {
        ClipboardManager manager = getSystemService(ClipboardManager.class);
        ClipData clip = ClipData.newPlainText(label, value);
        if (sensitive) {
            android.os.PersistableBundle flags = new android.os.PersistableBundle();
            flags.putBoolean("android.content.extra.IS_SENSITIVE", true);
            clip.getDescription().setExtras(flags);
        }
        manager.setPrimaryClip(clip);
        toast("Copied");
    }

    void hideKeyboard() {
        View focus = getCurrentFocus();
        if (focus != null) getSystemService(InputMethodManager.class).hideSoftInputFromWindow(focus.getWindowToken(), 0);
    }

    int dp(float value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    LinearLayout vertical() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    LinearLayout horizontal() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.HORIZONTAL);
        return layout;
    }

    GradientDrawable shape(int color, int stroke, int radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(radius));
        if (stroke != 0) drawable.setStroke(dp(1), stroke);
        return drawable;
    }

    LinearLayout card(LinearLayout parent) {
        LinearLayout card = vertical();
        card.setPadding(dp(14), dp(12), dp(14), dp(13));
        card.setBackground(shape(surface, border, 16));
        var params = new LinearLayout.LayoutParams(-1, -2);
        params.setMargins(0, dp(11), 0, dp(2));
        parent.addView(card, params);
        return card;
    }

    TextView text(String content, int sp, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(content);
        view.setTextSize(sp);
        view.setTextColor(color);
        if (bold) view.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return view;
    }

    TextView addText(LinearLayout parent, String value, int sp, int color, boolean bold) {
        TextView view = text(value, sp, color, bold);
        view.setPadding(0, dp(4), 0, dp(6));
        parent.addView(view);
        return view;
    }

    Button button(String label, boolean primary, Runnable task) {
        Button button = new Button(this);
        button.setAllCaps(false);
        button.setText(label);
        button.setTextSize(15);
        button.setMinHeight(dp(48));
        button.setMinimumHeight(dp(48));
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setPadding(dp(10), dp(8), dp(10), dp(8));
        button.setTextColor(primary ? onAccent : accent);
        button.setElevation(0);
        button.setStateListAnimator(null);
        int fill = primary ? accent : surface;
        int outline = primary ? 0 : border;
        button.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x2621634F), shape(fill, outline, 12), null));
        if (task != null) button.setOnClickListener(view -> task.run());
        return button;
    }

    ImageView logo() {
        ImageView image = new ImageView(this);
        image.setImageResource(R.drawable.ic_wingfactor);
        image.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return image;
    }

    TextView avatar(String name) {
        int end = name.isEmpty() ? 0 : name.offsetByCodePoints(0, 1);
        TextView view = text(end == 0 ? "?" : name.substring(0, end).toUpperCase(java.util.Locale.ROOT),
                17, accent, true);
        view.setGravity(Gravity.CENTER);
        view.setBackground(shape(selected, 0, 40));
        view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return view;
    }

    ImageButton icon(int drawable, String label, boolean primary, Runnable action) {
        ImageButton button = new ImageButton(this);
        button.setLayoutParams(new LinearLayout.LayoutParams(dp(48), dp(48)));
        button.setScaleType(ImageView.ScaleType.CENTER);
        button.setImageResource(drawable);
        button.setImageTintList(android.content.res.ColorStateList.valueOf(primary ? onAccent : accent));
        button.setContentDescription(label);
        button.setTooltipText(label);
        button.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(primary ? 0x33FFFFFF : 0x2621634F),
                primary ? shape(accent, 0, 24) : null, shape(Color.WHITE, 0, 24)));
        button.setOnClickListener(view -> action.run());
        return button;
    }

    void bottomNav(boolean dashboard, Runnable chats, Runnable bookings) {
        LinearLayout navigation = horizontal();
        navigation.setBackgroundColor(surface);
        navigation.setPadding(dp(12), dp(5), dp(12), dp(6));
        navItem(navigation, "Chats", R.drawable.ui_chat, !dashboard, chats);
        navItem(navigation, "Dashboard", R.drawable.ui_dashboard, dashboard, bookings);
        footer(navigation);
    }

    private void navItem(LinearLayout parent, String label, int icon, boolean active, Runnable action) {
        Button button = button(label, false, action);
        var drawable = getDrawable(icon).mutate();
        drawable.setTint(accent);
        button.setCompoundDrawablesRelativeWithIntrinsicBounds(null, drawable, null, null);
        button.setCompoundDrawablePadding(dp(2));
        button.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x2621634F), shape(active ? selected : surface, 0, 17), null));
        button.setSelected(active);
        button.setTextSize(12);
        button.setPadding(dp(8), dp(6), dp(8), dp(6));
        var params = new LinearLayout.LayoutParams(0, -2, 1);
        params.setMargins(dp(4), 0, dp(4), 0);
        parent.addView(button, params);
    }

    Button action(LinearLayout parent, String label, boolean primary, Runnable task) {
        Button result = button(label, primary, task);
        var params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(7);
        parent.addView(result, params);
        return result;
    }

    EditText field(LinearLayout parent, String label, int type, String value) {
        EditText field = new EditText(this);
        TextView caption = addText(parent, label, 14, text, true);
        field.setId(View.generateViewId());
        caption.setLabelFor(field.getId());
        field.setTextSize(16);
        field.setTextColor(text);
        field.setHintTextColor(muted);
        field.setInputType(type);
        field.setMinHeight(dp(48));
        field.setPadding(dp(12), dp(8), dp(12), dp(8));
        field.setBackground(shape(surface, border, 9));
        field.setText(value);
        parent.addView(field, new LinearLayout.LayoutParams(-1, -2));
        return field;
    }

    static String value(EditText input) { return input.getText().toString().trim(); }
    static int passwordType() { return InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD; }
}
