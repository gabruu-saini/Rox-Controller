package com.rox.controller;

import android.content.Context;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Low-latency REST client for PhoneServer.java on port 8080.
 * Uses a dedicated persistent HTTP/1.1 Keep-Alive Socket with TCP_NODELAY for keys, volume,
 * and mouse moves (~2–10 ms on LAN instead of 100–400 ms per fresh TCP handshake).
 */
final class TvApi {
    static final int PORT = 8080;
    private static final String UA = "RoxController/0.9 (Android)";

    static final class ApiResponse {
        final int code;
        final JSONObject json;
        final String error;

        ApiResponse(int code, JSONObject json, String error) {
            this.code = code;
            this.json = json;
            this.error = error;
        }

        boolean isOk() {
            return code == 200 && json != null && json.optBoolean("ok", false);
        }

        boolean isUnauth() {
            return code == 401;
        }

        String message() {
            if (json != null && json.has("error")) return json.optString("error");
            return error != null ? error : "Connection failed";
        }
    }

    private volatile String host;
    private volatile String token;

    // Dedicated persistent TCP_NODELAY socket for urgent interactive commands
    private final Object fastLock = new Object();
    private Socket fastSock;
    private InputStream fastIn;
    private OutputStream fastOut;
    private String fastHost = "";

    TvApi(String host, String token) {
        this.host = cleanHost(host);
        this.token = token == null ? "" : token;
    }

    void setHost(String h) {
        this.host = cleanHost(h);
        closeFast();
    }

    String getHost() { return host; }

    void setToken(String t) {
        this.token = t == null ? "" : t;
    }

    String getToken() { return token; }

    static String cleanHost(String raw) {
        if (raw == null) return "192.168.1.6";
        String s = raw.trim().replaceFirst("^https?://", "");
        int slash = s.indexOf('/');
        if (slash >= 0) s = s.substring(0, slash);
        int colon = s.indexOf(':');
        if (colon >= 0) s = s.substring(0, colon);
        return s.isEmpty() ? "192.168.1.6" : s;
    }

    String baseUrl() { return "http://" + host + ":" + PORT; }

    static String enc(String s) {
        try {
            return URLEncoder.encode(s == null ? "" : s, "UTF-8");
        } catch (Exception e) {
            return s == null ? "" : s;
        }
    }

    // ------------------------------------------------------------ persistent keep-alive fast path

    void warmFast() {
        synchronized (fastLock) {
            try {
                ensureFastSocket();
            } catch (Exception ignored) {
            }
        }
    }

    void closeFast() {
        synchronized (fastLock) {
            closeFastLocked();
        }
    }

    private void closeFastLocked() {
        try { if (fastSock != null) fastSock.close(); } catch (Exception ignored) {}
        fastSock = null;
        fastIn = null;
        fastOut = null;
        fastHost = "";
    }

    private void ensureFastSocket() throws Exception {
        String h = host;
        if (fastSock != null && !fastSock.isClosed() && fastSock.isConnected() && h.equals(fastHost)) {
            return;
        }
        closeFastLocked();
        Socket s = new Socket();
        s.setTcpNoDelay(true);
        s.setKeepAlive(true);
        s.setSoTimeout(3500);
        s.connect(new InetSocketAddress(h, PORT), 2500);
        fastSock = s;
        fastIn = new BufferedInputStream(s.getInputStream(), 8192);
        fastOut = s.getOutputStream();
        fastHost = h;
    }

    private ApiResponse fastRequest(String method, String path, byte[] body, String contentType) {
        synchronized (fastLock) {
            for (int attempt = 0; attempt < 2; attempt++) {
                try {
                    ensureFastSocket();
                    StringBuilder req = new StringBuilder();
                    req.append(method).append(' ').append(path).append(" HTTP/1.1\r\n")
                       .append("Host: ").append(host).append(':').append(PORT).append("\r\n")
                       .append("User-Agent: ").append(UA).append("\r\n")
                       .append("Connection: keep-alive\r\n");
                    if (!token.isEmpty()) {
                        req.append("X-Rox-Token: ").append(token).append("\r\n");
                        req.append("X-Token: ").append(token).append("\r\n");
                    }
                    int len = body == null ? 0 : body.length;
                    if (len > 0 && contentType != null) req.append("Content-Type: ").append(contentType).append("\r\n");
                    req.append("Content-Length: ").append(len).append("\r\n\r\n");
                    fastOut.write(req.toString().getBytes(StandardCharsets.US_ASCII));
                    if (len > 0) fastOut.write(body);
                    fastOut.flush();

                    String statusLine = readLine(fastIn);
                    if (statusLine == null || statusLine.isEmpty()) {
                        closeFastLocked();
                        continue;
                    }
                    int code = 0;
                    String[] sp = statusLine.split(" ");
                    if (sp.length >= 2) {
                        try { code = Integer.parseInt(sp[1]); } catch (Exception ignored) {}
                    }
                    int contentLen = -1;
                    boolean closeAfter = false;
                    String hdr;
                    while ((hdr = readLine(fastIn)) != null && !hdr.isEmpty()) {
                        String lower = hdr.toLowerCase(Locale.US);
                        if (lower.startsWith("content-length:")) {
                            try { contentLen = Integer.parseInt(hdr.substring(15).trim()); } catch (Exception ignored) {}
                        } else if (lower.startsWith("connection:") && lower.contains("close")) {
                            closeAfter = true;
                        }
                    }
                    String txt = "";
                    if (contentLen > 0) {
                        byte[] buf = new byte[contentLen];
                        int off = 0;
                        while (off < contentLen) {
                            int n = fastIn.read(buf, off, contentLen - off);
                            if (n < 0) throw new RuntimeException("EOF");
                            off += n;
                        }
                        txt = new String(buf, StandardCharsets.UTF_8);
                    }
                    if (closeAfter) closeFastLocked();
                    JSONObject obj = txt.isEmpty() ? new JSONObject() : new JSONObject(txt);
                    return new ApiResponse(code, obj, null);
                } catch (Exception e) {
                    closeFastLocked();
                    if (attempt == 1) {
                        return new ApiResponse(0, null, e.getMessage() != null ? e.getMessage() : "Can't reach TV");
                    }
                }
            }
            return new ApiResponse(0, null, "Can't reach TV");
        }
    }

    private static String readLine(InputStream in) throws Exception {
        StringBuilder sb = new StringBuilder();
        int b;
        while ((b = in.read()) >= 0) {
            if (b == '\n') break;
            if (b != '\r') sb.append((char) b);
            if (sb.length() > 8192) return null;
        }
        return b < 0 && sb.length() == 0 ? null : sb.toString();
    }

    // ------------------------------------------------------------ standard HTTP pool

    ApiResponse getJson(String path) { return requestJson("GET", path, null, null, 8000); }
    ApiResponse getJson(String path, int timeoutMs) { return requestJson("GET", path, null, null, timeoutMs); }
    ApiResponse postJson(String path, JSONObject body) {
        byte[] bytes = body == null ? new byte[0] : body.toString().getBytes(StandardCharsets.UTF_8);
        return requestJson("POST", path, bytes, body == null ? null : "application/json; charset=utf-8", 8000);
    }
    ApiResponse postBytes(String path, byte[] data, String contentType) {
        return requestJson("POST", path, data, contentType, 25000);
    }

    private ApiResponse requestJson(String method, String path, byte[] body, String contentType, int timeoutMs) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(baseUrl() + path);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod(method);
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(4500);
            conn.setReadTimeout(timeoutMs);
            conn.setUseCaches(false);
            conn.setRequestProperty("User-Agent", UA);
            if (!token.isEmpty()) {
                conn.setRequestProperty("X-Rox-Token", token);
                conn.setRequestProperty("X-Token", token);
            }
            if (body != null && body.length > 0) {
                conn.setDoOutput(true);
                if (contentType != null) conn.setRequestProperty("Content-Type", contentType);
                conn.setFixedLengthStreamingMode(body.length);
                try (OutputStream os = conn.getOutputStream()) { os.write(body); }
            }
            int code = conn.getResponseCode();
            InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            byte[] resp = is == null ? new byte[0] : readAll(is);
            String txt = new String(resp, StandardCharsets.UTF_8);
            JSONObject obj = txt.isEmpty() ? new JSONObject() : new JSONObject(txt);
            return new ApiResponse(code, obj, null);
        } catch (Exception e) {
            return new ApiResponse(0, null, e.getMessage() != null ? e.getMessage() : "Can't reach TV");
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    byte[] getBytes(String path, int timeoutMs) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(baseUrl() + path);
            conn = (HttpURLConnection) url.openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(4500);
            conn.setReadTimeout(timeoutMs);
            conn.setUseCaches(false);
            conn.setRequestProperty("User-Agent", UA);
            if (!token.isEmpty()) {
                conn.setRequestProperty("X-Rox-Token", token);
                conn.setRequestProperty("X-Token", token);
            }
            if (conn.getResponseCode() != 200) return null;
            return readAll(conn.getInputStream());
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    // ------------------------------------------------------------ endpoints

    // Urgent interactive endpoints -> persistent TCP_NODELAY socket
    ApiResponse key(String k, int n) { return fastRequest("POST", "/api/key?k=" + enc(k) + "&n=" + n, null, null); }
    ApiResponse home() { return fastRequest("POST", "/api/home", null, null); }
    ApiResponse volumeSet(int v) { return fastRequest("POST", "/api/volume?v=" + v, null, null); }
    ApiResponse mouse(int dx, int dy, int wheel, int click) {
        return fastRequest("POST", "/api/mouse?dx=" + dx + "&dy=" + dy + "&w=" + wheel + "&click=" + click, null, null);
    }
    ApiResponse text(String t) {
        try {
            byte[] b = new JSONObject().put("text", t).toString().getBytes(StandardCharsets.UTF_8);
            return fastRequest("POST", "/api/text", b, "application/json; charset=utf-8");
        } catch (Exception e) {
            return new ApiResponse(0, null, e.getMessage());
        }
    }

    // Standard endpoints -> separate pool so urgent keys never wait
    ApiResponse pair() { return postJson("/api/pair", null); }
    ApiResponse pairStatus(String id) { return getJson("/api/pair/status?id=" + enc(id)); }
    ApiResponse pairWithOtp(String otp) {
        try {
            JSONObject body = new JSONObject().put("otp", otp == null ? "" : otp.trim());
            return postJson("/api/pair/otp", body);
        } catch (Exception e) {
            return new ApiResponse(0, null, e.getMessage());
        }
    }
    ApiResponse unpair() { return postJson("/api/unpair", null); }
    ApiResponse state() { return getJson("/api/state"); }
    ApiResponse remoteStatus() { return getJson("/api/remote"); }
    ApiResponse nowPlaying() { return getJson("/api/now"); }
    ApiResponse imeState() { return getJson("/api/ime"); }
    ApiResponse health() { return getJson("/api/health"); }
    // Keep both halves of a config read/modify/write on one TV, even if pairing changes.
    TvApi pairedSnapshot() {
        return token.isEmpty() ? null : new TvApi(host, token);
    }

    boolean samePairing(TvApi peer) {
        return host.equals(peer.host) && token.equals(peer.token);
    }

    ApiResponse localSend(boolean start) {
        return postJson(start ? "/api/localsend/start" : "/api/localsend/stop", null);
    }

    ApiResponse getWatchdog() {
        return getJson("/api/watchdog", 4000);
    }

    ApiResponse setWatchdog(boolean enabled) {
        byte[] bytes = ("{\"enabled\":" + (enabled ? "true" : "false") + "}").getBytes(StandardCharsets.UTF_8);
        return requestJson("POST", "/api/watchdog", bytes, "application/json; charset=utf-8", 4000);
    }

    ApiResponse getTvConfig() { return getJson("/api/config"); }
    synchronized ApiResponse postTvConfig(JSONObject cfg) { return postJson("/api/config", cfg); }
    synchronized ApiResponse resetTvConfig() { return postJson("/api/config/reset", null); }
    ApiResponse brightness() { return getJson("/api/brightness", 4000); }
    ApiResponse setBrightness(int percent) {
        int p = Math.max(0, Math.min(100, percent));
        byte[] bytes = ("{\"percent\":" + p + "}").getBytes(StandardCharsets.UTF_8);
        return requestJson("POST", "/api/brightness", bytes, "application/json; charset=utf-8", 4000);
    }
    ApiResponse resetBrightness() {
        byte[] bytes = "{\"reset\":true}".getBytes(StandardCharsets.UTF_8);
        return requestJson("POST", "/api/brightness", bytes, "application/json; charset=utf-8", 4000);
    }
    ApiResponse uiDump() { return getJson("/api/ui", 6000); }
    ApiResponse tapScreen(int x, int y) { return postJson("/api/tap?x=" + x + "&y=" + y, null); }
    void showSetupOverlay(String title, String detail, int pct) {
        try {
            int p = Math.max(0, Math.min(100, pct));
            requestJson("POST", "/api/overlay?mode=setup&title=" + enc(title == null ? "" : title)
                    + "&detail=" + enc(detail == null ? "" : detail) + "&pct=" + p, new byte[0], null, 1500);
        } catch (Throwable ignored) {
        }
    }
    void showAiOverlay(String text) {
        try {
            requestJson("POST", "/api/overlay?mode=ai&text=" + enc(text == null ? "" : text),
                    new byte[0], null, 1500);
        } catch (Throwable ignored) {
        }
    }
    void clearOverlay() {
        try {
            requestJson("POST", "/api/overlay?mode=clear", new byte[0], null, 1500);
        } catch (Throwable ignored) {
        }
    }
    ApiResponse tvSetting(String key, String value) {
        return postJson("/api/settings?key=" + enc(key) + "&value=" + enc(value), null);
    }
    ApiResponse settingsCapabilities() { return getJson("/api/settings/capabilities", 6000); }
    ApiResponse settingsState() { return getJson("/api/settings/state", 8000); }
    ApiResponse postSettings(String section, JSONObject body) {
        return postJson("/api/settings/" + section, body == null ? new JSONObject() : body);
    }
    ApiResponse fix(String action, String pkg) {
        return postJson("/api/fix?action=" + enc(action) + (pkg != null ? "&pkg=" + enc(pkg) : ""), null);
    }
    ApiResponse openApp(String pkg) { return postJson("/api/open?app=" + enc(pkg), null); }
    ApiResponse openInput(String label) { return postJson("/api/input?name=" + enc(label), null); }
    ApiResponse youtube(String url) { return postJson("/api/youtube?url=" + enc(url), null); }
    ApiResponse openUrl(String url) { return postJson("/api/open_url?url=" + enc(url), null); }
    ApiResponse playMedia(String app, String query, String uri, boolean autoPlay) {
        StringBuilder path = new StringBuilder("/api/play?app=").append(enc(app));
        if (uri != null && !uri.isEmpty()) path.append("&uri=").append(enc(uri));
        if (query != null && !query.isEmpty()) path.append("&q=").append(enc(query));
        if (autoPlay) path.append("&play=1");
        return postJson(path.toString(), null);
    }

    static final class YtResult {
        final String videoId;
        final String title;
        YtResult(String videoId, String title) { this.videoId = videoId; this.title = title; }
    }

    /** Resolves a natural query (even with typos like "tutor chema y") to the top YouTube video ID. */
    static YtResult resolveYoutubeVideo(String query) {
        if (query == null || query.trim().isEmpty()) return null;
        HttpURLConnection conn = null;
        try {
            URL url = new URL("https://www.youtube.com/results?search_query=" + enc(query.trim()));
            conn = (HttpURLConnection) url.openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(4500);
            conn.setReadTimeout(6500);
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36");
            conn.setRequestProperty("Accept-Language", "en-US,en;q=0.9");
            if (conn.getResponseCode() != 200) return null;
            byte[] data = readAll(conn.getInputStream());
            String html = new String(data, StandardCharsets.UTF_8);
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("\"videoRenderer\":\\{\"videoId\":\"([A-Za-z0-9_-]{11})\".*?\"title\":\\{\"runs\":\\[\\{\"text\":\"([^\"]+)\"")
                    .matcher(html);
            if (m.find()) {
                return new YtResult(m.group(1), m.group(2).replace("\\u0026", "&").replace("\\\"", "\""));
            }
            java.util.regex.Matcher idOnly = java.util.regex.Pattern
                    .compile("\"videoId\":\"([A-Za-z0-9_-]{11})\"").matcher(html);
            if (idOnly.find()) {
                return new YtResult(idOnly.group(1), query.trim());
            }
        } catch (Exception ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
        return null;
    }
    ApiResponse showPhoto(String id) { return postJson("/api/photo/show?id=" + enc(id), null); }
    ApiResponse deletePhoto(String id) { return postJson("/api/photo/delete?id=" + enc(id), null); }
    ApiResponse addPhoto(byte[] jpeg) { return postBytes("/api/photo", jpeg, "image/jpeg"); }
    ApiResponse replacePhoto(String id, byte[] jpeg) { return postBytes("/api/photo/replace?id=" + enc(id), jpeg, "image/jpeg"); }
    ApiResponse setOriginal(String id, byte[] jpeg) { return postBytes("/api/photo/original?id=" + enc(id), jpeg, "image/jpeg"); }

    private static byte[] readAll(InputStream in) throws Exception {
        try (InputStream is = in; ByteArrayOutputStream bo = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
            return bo.toByteArray();
        }
    }

    static String discoverTv(Context ctx, String preferredIp) {
        if (probeTv(preferredIp)) return preferredIp;
        String prefix = localSubnetPrefix(ctx);
        if (prefix == null) return null;
        AtomicReference<String> found = new AtomicReference<>(null);
        ExecutorService ex = Executors.newFixedThreadPool(32);
        List<Integer> hosts = new ArrayList<>(254);
        for (int i = 1; i <= 254; i++) hosts.add(i);
        CountDownLatch latch = new CountDownLatch(hosts.size());
        for (int i : hosts) {
            final String ip = prefix + i;
            ex.execute(() -> {
                try {
                    if (found.get() == null && probeTv(ip)) found.compareAndSet(null, ip);
                } finally {
                    latch.countDown();
                }
            });
        }
        try { latch.await(); } catch (InterruptedException ignored) {}
        finally { ex.shutdownNow(); }
        return found.get();
    }

    static boolean probeTv(String ip) {
        return probeTv(ip, 280, 8000);
    }

    static boolean probeTv(String ip, int connectTimeoutMs, int readTimeoutMs) {
        if (ip == null || ip.trim().isEmpty()) return false;
        String cleanIp = ip.trim();
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(cleanIp, PORT), connectTimeoutMs);
        } catch (Exception e) {
            return false;
        }
        TvApi api = new TvApi(cleanIp, "");
        ApiResponse r = api.getJson("/api/pair/status?id=__probe__", readTimeoutMs);
        return r.code == 200 && r.json != null && r.json.optString("error").contains("No pairing request");
    }

    @SuppressWarnings("deprecation")
    private static String localSubnetPrefix(Context ctx) {
        try {
            WifiManager wm = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm == null) return null;
            WifiInfo info = wm.getConnectionInfo();
            if (info == null) return null;
            int ip = info.getIpAddress();
            if (ip == 0) return null;
            return String.format(Locale.US, "%d.%d.%d.", ip & 0xff, (ip >> 8) & 0xff, (ip >> 16) & 0xff);
        } catch (Exception e) {
            return null;
        }
    }
}
