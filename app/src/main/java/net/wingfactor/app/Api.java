package net.wingfactor.app;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpCookie;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.net.ssl.HttpsURLConnection;

final class Api {
    static final String ORIGIN = "https://wingfactor.net";
    static final String SUPPORT = "/support/api/";
    private static final String DASHBOARD = "https://nmgjkexfgytjivxudsmo.supabase.co/functions/v1/wingfactor-mobile-counts";
    static final String CHAT_STAFF = "chat.staff";
    static final String CHAT_MEMBER = "chat.member";
    private final SessionVault vault;

    Api(SessionVault vault) {
        this.vault = vault;
    }

    static final class Failure extends IOException {
        final int status;

        Failure(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    JSONObject get(String path, String lane) throws Exception {
        return object(request("GET", path, lane, null));
    }

    JSONArray array(String path, String lane) throws Exception {
        Object data = request("GET", path, lane, null);
        if (data instanceof JSONArray items) return items;
        throw new IOException("Unexpected server response.");
    }

    JSONObject post(String path, String lane, JSONObject payload) throws Exception {
        return object(request("POST", path, lane, payload));
    }

    JSONObject requestObject(String method, String path, String lane, JSONObject data) throws Exception {
        return object(request(method, path, lane, data));
    }

    JSONObject bookingCounts(String period) throws Exception {
        return object(exchange("GET", URI.create(DASHBOARD + "?period=" + encode(period)), CHAT_STAFF,
                java.util.Collections.emptyMap(), null, null, false));
    }

    private Object request(String method, String path, String lane, JSONObject payload) throws Exception {
        if (!path.startsWith(SUPPORT) || path.contains("..")) throw new IOException("Invalid request path.");
        return exchange(method, URI.create(ORIGIN + path), lane, java.util.Collections.emptyMap(), "application/json",
                payload == null ? null : payload.toString().getBytes(StandardCharsets.UTF_8), false);
    }

    JSONObject attachment(String path, String lane, Attachment file) throws Exception {
        return object(exchange("POST", URI.create(ORIGIN + path), lane, java.util.Collections.singletonMap("X-Filename", encode(file.name)),
                file.type, file.data, false));
    }

    String media(String path, String lane) throws Exception {
        return (String) exchange("GET", URI.create(ORIGIN + path), lane, java.util.Collections.emptyMap(), null, null, true);
    }

    synchronized void clear(String lane) {
        vault.remove("cookie." + lane);
    }

    private Object exchange(String method, URI uri, String lane, Map<String, String> headers,
                            String type, byte[] data, boolean redirect) throws Exception {
        boolean firstParty = "wingfactor.net".equals(uri.getHost());
        boolean dashboard = DASHBOARD.equals(uri.getScheme() + "://" + uri.getRawAuthority() + uri.getRawPath());
        if (!secure(uri) || (!firstParty && !dashboard)) throw new IOException("Invalid service address.");
        if (dashboard && (!"GET".equals(method) || !CHAT_STAFF.equals(lane))) {
            throw new IOException("Invalid dashboard request.");
        }
        HttpsURLConnection connection = (HttpsURLConnection) uri.toURL().openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setUseCaches(false);
        connection.setConnectTimeout(12_000);
        connection.setReadTimeout(data != null && data.length > 262_144 ? 75_000 : 20_000);
        connection.setRequestMethod(method);
        connection.setRequestProperty("Accept", "application/json");
        if (firstParty) connection.setRequestProperty("Origin", ORIGIN);
        if (type != null) connection.setRequestProperty("Content-Type", type);
        String cookies = lane == null ? "" : cookieHeader(lane);
        if (!cookies.isEmpty()) connection.setRequestProperty("Cookie", cookies);
        for (var header : headers.entrySet()) connection.setRequestProperty(header.getKey(), header.getValue());
        try {
            if (data != null) {
                connection.setDoOutput(true);
                connection.setFixedLengthStreamingMode(data.length);
                try (OutputStream output = connection.getOutputStream()) {
                    output.write(data);
                }
            }
            int code = connection.getResponseCode();
            if (redirect && code == 302) {
                String location = connection.getHeaderField("Location");
                if (!signedAddress(location)) throw new IOException("The attachment link is invalid.");
                return location;
            }
            if (firstParty && lane != null && code >= 200 && code < 300) updateCookies(lane, connection.getHeaderFields(), cookies);
            String body;
            try (InputStream input = code >= 400 ? connection.getErrorStream() : connection.getInputStream()) {
                body = input == null ? "" : new String(read(input, 6 * 1024 * 1024), StandardCharsets.UTF_8);
            }
            Object parsed = null;
            if (!body.trim().isEmpty()) {
                try {
                    parsed = new JSONTokener(body).nextValue();
                } catch (org.json.JSONException ignored) {
                    // Gateway errors sometimes have an HTML body.
                }
            }
            if (code < 200 || code >= 300) {
                String message = "";
                if (code < 500 && parsed instanceof JSONObject error) {
                    for (String key : java.util.Arrays.asList("error_description", "msg", "message", "error")) {
                        Object value = error.opt(key);
                        if (value instanceof String text && !text.trim().isEmpty()) {
                            message = text.substring(0, Math.min(text.length(), 320));
                            break;
                        }
                    }
                }
                if (message.trim().isEmpty()) message = code >= 500
                        ? "WingFactor is temporarily unavailable. Try again shortly."
                        : code == 401 ? "Sign in to continue." : "Unable to complete this request (" + code + ").";
                throw new Failure(code, message);
            }
            if (redirect) throw new IOException("No attachment link was returned.");
            if (body.trim().isEmpty()) return new JSONObject();
            if (parsed == null) throw new IOException("Unable to read the service response.");
            return parsed;
        } finally {
            connection.disconnect();
        }
    }

    private synchronized String cookieHeader(String lane) {
        String key = "cookie." + lane;
        try {
            JSONObject stored = new JSONObject(vault.get(key));
            var entries = stored.keys();
            StringBuilder result = new StringBuilder();
            while (entries.hasNext()) {
                String name = entries.next();
                if (result.length() > 0) result.append("; ");
                result.append(name).append('=').append(stored.getString(name));
            }
            return result.toString();
        } catch (org.json.JSONException ignored) {
            return "";
        }
    }

    private synchronized void updateCookies(String lane, Map<String, List<String>> headers, String sent) throws Exception {
        if (!cookieHeader(lane).equals(sent)) return;
        JSONObject updated = new JSONObject();
        for (String pair : sent.split("; ")) {
            int index = pair.indexOf('=');
            if (index > 0) updated.put(pair.substring(0, index), pair.substring(index + 1));
        }
        boolean changed = false;
        for (var header : headers.entrySet()) {
            if (!"set-cookie".equalsIgnoreCase(header.getKey())) continue;
            for (String value : header.getValue()) {
                for (HttpCookie cookie : HttpCookie.parse(value)) {
                    String name = cookie.getName();
                    if (!"wf_session".equals(name) || !cookie.getSecure()) continue;
                    if (cookie.getMaxAge() == 0 || cookie.getValue().isEmpty()) {
                        changed |= updated.remove(name) != null;
                    } else if (cookie.getValue().matches("[A-Za-z0-9._~%+=/\\-]+")
                            && !cookie.getValue().equals(updated.optString(name))) {
                        updated.put(name, cookie.getValue());
                        changed = true;
                    }
                }
            }
        }
        if (changed) vault.put("cookie." + lane, updated.length() == 0 ? "" : updated.toString());
    }

    static boolean signedAddress(String value) {
        if (value == null) return false;
        try {
            URI uri = URI.create(value);
            return storageHost(uri) && uri.getPath().startsWith("/storage/v1/object/sign/");
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static boolean storageHost(URI uri) {
        String host = uri.getHost();
        return secure(uri) && host != null && host.toLowerCase(Locale.ROOT).matches("[a-z0-9]{20}\\.supabase\\.co");
    }

    private static boolean secure(URI uri) {
        return "https".equals(uri.getScheme()) && uri.getRawUserInfo() == null
                && (uri.getPort() == -1 || uri.getPort() == 443);
    }

    static String encode(String value) {
        try {
            return URLEncoder.encode(value, "UTF-8").replace("+", "%20");
        } catch (java.io.UnsupportedEncodingException impossible) {
            throw new AssertionError(impossible);
        }
    }

    static byte[] read(InputStream stream, int max) throws IOException {
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int count;
        while ((count = stream.read(buffer)) != -1) {
            if (count > max - result.size()) throw new IOException("The file or response exceeds the size limit.");
            result.write(buffer, 0, count);
        }
        return result.toByteArray();
    }

    private static JSONObject object(Object value) throws IOException {
        if (value instanceof JSONObject object) return object;
        throw new IOException("Unexpected server response.");
    }
}
