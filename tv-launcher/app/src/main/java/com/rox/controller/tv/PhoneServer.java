package com.rox.controller.tv;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.net.Uri;
import android.media.AudioManager;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import android.os.SystemClock;
import android.os.UserManager;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * The phone control page: a tiny HTTP server on the home network (port 8080).
 *
 * A phone pairs once: it asks, the TV shows "Allow this phone to control the TV?" and someone
 * answers with the remote; the phone then gets a token it keeps. Every other call needs that token
 * (header X-Token or ?t=), so guests on the Wi-Fi can't use it. GET works for every action so Siri
 * Shortcuts can use plain URLs.
 */
final class PhoneServer {

    static final int PORT = 8080;
    static final int BACKEND_PORT = 8081;
    private static final int MAX_BODY = 12 * 1024 * 1024;

    private final Context c;
    private final SharedPreferences prefs;
    private final String tvdSecret;
    private volatile boolean tvdActive;
    private volatile boolean stopped;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService pool = Executors.newFixedThreadPool(10);
    private final ExecutorService uiDumpPool = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "rox-ui-dump");
        t.setDaemon(true);
        return t;
    });
    private final StatusOverlay overlay;
    private final AudioManager audio;
    private final SecureRandom rnd = new SecureRandom();
    private volatile ServerSocket server;
    private final KeyInjector keys;
    private final TvdClient tvd;
    private final HomeWatchdog watchdog;
    private final BrightnessEngine brightness;
    private final TvSettingsController settingsCtrl;
    private volatile boolean connecting;
    private volatile JSONObject cachedNow;
    private volatile long cachedNowAt;
    private volatile JSONObject cachedIme;
    private volatile long cachedImeAt;
    private volatile int cachedScreenW;
    private volatile int cachedScreenH;
    private Runnable sleepTimerTask;

    // pairing: a phone asks, the TV shows "Allow this phone…?" over whatever is on screen, and
    // someone in the room answers with the remote. Nothing to guess from the network. One request
    // at a time, at most one prompt every 10 s, and a phone that was refused waits a minute.
    private static final class Request {
        String id, ip;
        long until;
        int state;   // 0 waiting, 1 allowed, 2 refused
        String token;
    }
    private Request request;
    private long lastPromptAt;
    private final Map<String, Long> refusedUntil = new HashMap<>();
    private PairingPrompt prompt;

    // apps (with banners) are cached briefly: rendering them is the slow part
    private AppRepo.Result apps;
    private long appsAt;
    private final Map<String, byte[]> bannerPng = new HashMap<>();

    PhoneServer(Context c) {
        this.c = c.getApplicationContext();
        prefs = this.c.getSharedPreferences("phone", Context.MODE_PRIVATE);
        String sec = prefs.getString("tvd_secret", "");
        if (sec.isEmpty()) {
            sec = randomHex(16);
            prefs.edit().putString("tvd_secret", sec).apply();
        }
        tvdSecret = sec;
        audio = (AudioManager) this.c.getSystemService(Context.AUDIO_SERVICE);
        keys = new KeyInjector(this.c);
        overlay = new StatusOverlay(this.c);
        tvd = new TvdClient(PORT, tvdSecret);
        TvdClient.setShared(tvd);
        watchdog = new HomeWatchdog(
                new HomeWatchdog.Store() {
                    @Override public boolean read() { return RuntimeConfig.watchdogEnabled(PhoneServer.this.c); }
                    @Override public boolean write(boolean on) { return RuntimeConfig.setWatchdogEnabled(PhoneServer.this.c, on); }
                },
                new HomeWatchdog.Bridge() {
                    @Override public TvdClient.Result get() { return tvd.getWatchdog(); }
                    @Override public TvdClient.Result set(boolean on) { return tvd.setWatchdog(on); }
                });
        HomeWatchdog.installShared(watchdog);
        brightness = BrightnessEngine.get(this.c);
        settingsCtrl = new TvSettingsController(new AndroidTvSettingsStore(this.c, audio, keys, tvd), brightness);
    }

    static final class LifecycleGate {
        private boolean stopped;
        private int generation;

        synchronized int startGen() {
            return generation;
        }

        synchronized boolean isStopped() {
            return stopped;
        }

        synchronized boolean runIfActive(int expectedGen, Runnable bindAction) {
            if (stopped || generation != expectedGen) return false;
            bindAction.run();
            return true;
        }

        synchronized void stop(Runnable clearAction) {
            stopped = true;
            generation++;
            if (clearAction != null) clearAction.run();
        }
    }

    private final LifecycleGate lifecycleGate = new LifecycleGate();

    void start() {
        Thread t = new Thread(this::bootAndServe, "phone-server");
        t.setDaemon(true);
        t.start();
    }

    void stop() {
        lifecycleGate.stop(() -> {
            stopped = true;
            tvdActive = false;
            tvd.setHybridActive(false);
            brightness.clearServer(tvd);
        });
        HomeWatchdog.clearShared(watchdog);
        if (TvdClient.shared() == tvd) TvdClient.setShared(null);
        if (overlay != null) overlay.clear();
        if (prompt != null) {
            PairingPrompt p = prompt;
            prompt = null;
            runOnMain(() -> p.dismiss(false));
        }
        try {
            if (server != null) server.close();
        } catch (Exception ignored) {
        }
        uiDumpPool.shutdownNow();
        pool.shutdownNow();
    }

    private boolean bindServerIfActive(int startGen, boolean hybrid) {
        return lifecycleGate.runIfActive(startGen, () -> {
            tvdActive = hybrid;
            tvd.setHybridActive(hybrid);
            brightness.bindServer(tvd, hybrid, action -> lifecycleGate.runIfActive(startGen, action));
        });
    }

    private void bootAndServe() {
        final int startGen = lifecycleGate.startGen();
        if (lifecycleGate.isStopped()) return;
        // Hybrid mode: if the lightweight Rust tvd daemon is present (or already running on :8080),
        // serve app-only routes on loopback 127.0.0.1:8081 behind tvd. Otherwise serve pure Java on :8080.
        int ping = pingTvdStatus();
        if (lifecycleGate.isStopped()) return;
        if (ping == 200) {
            if (!bindServerIfActive(startGen, true)) return;
            acceptLoop(true, BACKEND_PORT);
            return;
        }
        try {
            if (ping == 403) {
                keys.exec("pkill -x tvd 2>/dev/null || true");
                Thread.sleep(200);
                if (lifecycleGate.isStopped()) return;
            }
            String hasTvd = keys.exec("test -x /data/local/tmp/tvd && echo OK || echo NO");
            if (lifecycleGate.isStopped()) return;
            if (hasTvd != null && hasTvd.contains("OK")) {
                ServerSocket ss = new ServerSocket();
                ss.setReuseAddress(true);
                ss.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), BACKEND_PORT));
                if (lifecycleGate.isStopped()) {
                    try { ss.close(); } catch (Exception ignored) {}
                    return;
                }
                server = ss;
                tvdActive = true;

                keys.exec("pkill -x tvd 2>/dev/null || true; sleep 0.1; "
                        + "TVD_SECRET='" + tvdSecret + "' nohup /data/local/tmp/tvd "
                        + "--listen 0.0.0.0:" + PORT + " --backend 127.0.0.1:" + BACKEND_PORT
                        + " </dev/null >/data/local/tmp/tvd.log 2>&1 &");
                boolean up = false;
                for (int i = 0; i < 10 && !lifecycleGate.isStopped(); i++) {
                    Thread.sleep(250);
                    if (lifecycleGate.isStopped()) break;
                    if (pingTvdStatus() == 200) {
                        up = true;
                        break;
                    }
                }
                if (up && bindServerIfActive(startGen, true)) {
                    notifyTvdReload();
                    serveLoop(ss);
                    return;
                }
                if (lifecycleGate.isStopped()) {
                    try { ss.close(); } catch (Exception ignored) {}
                    return;
                }
                tvdActive = false;
                tvd.setHybridActive(false);
                try { ss.close(); } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {
            if (lifecycleGate.isStopped()) return;
            tvdActive = false;
            tvd.setHybridActive(false);
        }
        if (!bindServerIfActive(startGen, false)) return;
        acceptLoop(false, PORT);
    }

    private void acceptLoop(boolean loopbackOnly, int port) {
        while (!stopped) {
            try (ServerSocket ss = new ServerSocket()) {
                ss.setReuseAddress(true);
                InetAddress bind = loopbackOnly ? InetAddress.getByName("127.0.0.1") : null;
                ss.bind(new InetSocketAddress(bind, port));
                server = ss;
                serveLoop(ss);
            } catch (Exception e) {
                if (stopped || pool.isShutdown()) return;
                try {
                    Thread.sleep(5000);   // port busy or network changed: try again
                } catch (InterruptedException ie) {
                    return;
                }
            }
        }
    }

    private void serveLoop(ServerSocket ss) throws Exception {
        if (tvdActive && !stopped && !pool.isShutdown()) {
            pool.execute(() -> {
                if (!stopped && tvdActive) watchdog.reconcile();
            });
        }
        while (!stopped && !ss.isClosed()) {
            Socket s = ss.accept();
            pool.execute(() -> handle(s));
        }
    }

    // ---------------------------------------------------------------- HTTP

    private static final class Req {
        String method, path;
        boolean hasQuery;
        final Map<String, String> query = new HashMap<>();
        final Map<String, Integer> queryCounts = new HashMap<>();
        final Map<String, String> headers = new HashMap<>();
        byte[] body = new byte[0];
        int length;
        String ip = "";
    }

    private static final QrOtpManager SHARED_OTP = new QrOtpManager();
    private static volatile Runnable onQrPairedListener;

    static String issueQrOtp() {
        return SHARED_OTP.generate(System.currentTimeMillis());
    }

    static long getQrOtpRemainingMs() {
        return SHARED_OTP.getRemainingMs(System.currentTimeMillis());
    }

    static void clearQrOtp() {
        SHARED_OTP.clear();
    }

    static void setOnQrPairedListener(Runnable listener) {
        onQrPairedListener = listener;
    }

    /** Routes anyone on the network may call (pairing, the page itself); their bodies are tiny. */
    private static final Set<String> OPEN = new HashSet<>(java.util.Arrays.asList(
            "/", "/index.html", "/icon.png", "/favicon.ico", "/api/pair", "/api/pair/status", "/api/pair/otp"));
    private static final int MAX_OPEN_BODY = 4096;
    private static final int MAX_WATCHDOG_BODY = 128;
    private static final int MAX_HEADER_BYTES = 32768;
    private static final int MAX_HEADERS = 100;

    static boolean isOpenPath(String path) {
        return path != null && OPEN.contains(path);
    }

    static Boolean parseWatchdogBody(byte[] body) {
        if (body == null || body.length > MAX_WATCHDOG_BODY) return null;
        String text = new String(body, StandardCharsets.UTF_8);
        byte[] b = text.getBytes(StandardCharsets.UTF_8);
        if (b.length != body.length) return null;
        int i = skipJsonWs(b, 0);
        if (i >= b.length || b[i++] != '{') return null;
        i = skipJsonWs(b, i);
        if (!matchesLit(b, i, "\"enabled\"")) return null;
        i += 9;
        i = skipJsonWs(b, i);
        if (i >= b.length || b[i++] != ':') return null;
        i = skipJsonWs(b, i);
        Boolean val;
        if (matchesLit(b, i, "true")) {
            val = Boolean.TRUE;
            i += 4;
        } else if (matchesLit(b, i, "false")) {
            val = Boolean.FALSE;
            i += 5;
        } else {
            return null;
        }
        i = skipJsonWs(b, i);
        if (i >= b.length || b[i++] != '}') return null;
        i = skipJsonWs(b, i);
        return i == b.length ? val : null;
    }

    private static int skipJsonWs(byte[] b, int i) {
        while (i < b.length && (b[i] == ' ' || b[i] == '\t' || b[i] == '\r' || b[i] == '\n')) i++;
        return i;
    }

    private static boolean matchesLit(byte[] b, int i, String lit) {
        if (i + lit.length() > b.length) return false;
        for (int j = 0; j < lit.length(); j++) {
            if (b[i + j] != (byte) lit.charAt(j)) return false;
        }
        return true;
    }

    private static boolean isJsonContentType(String raw) {
        if (raw == null || raw.isEmpty()) return false;
        String[] parts = raw.split(";");
        if (!"application/json".equals(parts[0].trim().toLowerCase(Locale.US))) return false;
        for (int i = 1; i < parts.length; i++) {
            String p = parts[i].trim().toLowerCase(Locale.US);
            if (!p.isEmpty() && !"charset=utf-8".equals(p) && !"charset=\"utf-8\"".equals(p)) {
                return false;
            }
        }
        return true;
    }

    private void handle(Socket s) {
        try (Socket sock = s) {
            sock.setTcpNoDelay(true);
            sock.setSoTimeout(45_000);
            InputStream in = new BufferedInputStream(sock.getInputStream());
            OutputStream out = sock.getOutputStream();
            for (int n = 0; n < 500; n++) {
                Req r = read(in);
                if (r == null) return;
                boolean isLoopback = sock.getInetAddress().isLoopbackAddress();
                boolean fromTvd = isLoopback && tvdSecretOk(r);
                if (r.path.startsWith("/internal/")) {
                    if (!fromTvd || !tvdActive) {
                        json(out, 403, err("forbidden"), false);
                        return;
                    }
                    if ("/internal/tokens".equals(r.path)) {
                        if (!readBody(in, r)) return;
                        StringBuilder sb = new StringBuilder();
                        for (String tok : prefs.getStringSet("tokens", new HashSet<>())) {
                            if (tok != null && !tok.isEmpty()) sb.append(tok).append('\n');
                        }
                        send(out, 200, "text/plain; charset=utf-8", sb.toString().getBytes(StandardCharsets.UTF_8), null, false);
                        return;
                    }
                    if ("/internal/watchdog-consent".equals(r.path)) {
                        if (!"GET".equals(r.method)) {
                            json(out, 405, err("method_not_allowed"), false);
                            return;
                        }
                        if (!r.query.isEmpty() || r.length != 0
                                || r.headers.containsKey("x-tvd-ip")
                                || r.headers.containsKey("x-forwarded-for")) {
                            json(out, 403, err("forbidden"), false);
                            return;
                        }
                        UserManager um = (UserManager) c.getSystemService(Context.USER_SERVICE);
                        if (um != null && !um.isUserUnlocked()) {
                            json(out, 503, HomeWatchdog.errorJson("unavailable"), false);
                            return;
                        }
                        String flag = RuntimeConfig.watchdogEnabled(c) ? "true" : "false";
                        send(out, 200, "application/json; charset=utf-8",
                                ("{\"enabled\":" + flag + "}").getBytes(StandardCharsets.UTF_8),
                                "no-store", false);
                        return;
                    }
                    json(out, 403, err("forbidden"), false);
                    return;
                }
                String realIp = fromTvd ? r.headers.get("x-tvd-ip") : null;
                r.ip = (realIp != null && !realIp.isEmpty()) ? realIp : sock.getInetAddress().getHostAddress();
                String connHdr = r.headers.getOrDefault("connection", "").toLowerCase(Locale.US);
                boolean keepAlive = !"close".equals(connHdr);
                boolean isAuth = authorised(r);
                if ("/api/watchdog".equals(r.path) && isAuth) {
                    if ("GET".equals(r.method) && r.length > 0) {
                        json(out, 400, HomeWatchdog.errorJson("invalid_request"), false);
                        return;
                    }
                    if ("POST".equals(r.method) && r.length > MAX_WATCHDOG_BODY) {
                        json(out, 413, HomeWatchdog.errorJson("too_large"), false);
                        return;
                    }
                }
                if ("/api/brightness".equals(r.path) && isAuth) {
                    if ("GET".equals(r.method) && r.length > 0) {
                        json(out, 400, err("invalid_request"), false);
                        return;
                    }
                    if ("POST".equals(r.method) && r.length > BrightnessPolicy.MAX_BODY_BYTES) {
                        json(out, 413, err("too_large"), false);
                        return;
                    }
                }
                if ("/api/settings/display".equals(r.path) && isAuth
                        && r.length > BrightnessPolicy.MAX_DISPLAY_BODY_BYTES) {
                    json(out, 413, err("too_large"), false);
                    return;
                }
                int max = isOpenPath(r.path) ? MAX_OPEN_BODY
                        : ("/api/config".equals(r.path) && isAuth) ? RuntimeConfig.MAX_BYTES
                        : isAuth ? MAX_BODY : 0;
                if (r.length > max) {
                    json(out, isOpenPath(r.path) || isAuth ? 413 : 401,
                            err(isAuth || isOpenPath(r.path) ? "too large" : "not paired"), false);
                    return;
                }
                if (!readBody(in, r)) return;
                route(r, out, keepAlive, fromTvd);
                if (!keepAlive) return;
            }
        } catch (Exception ignored) {
        }
    }

    private static boolean isSingletonHeader(String name) {
        return "content-length".equals(name) || "transfer-encoding".equals(name)
                || "expect".equals(name) || "host".equals(name) || "connection".equals(name)
                || "content-type".equals(name) || "x-tvd-secret".equals(name)
                || "x-rox-token".equals(name) || "x-token".equals(name)
                || "x-tvd-ip".equals(name) || "x-forwarded-for".equals(name);
    }

    private static Req read(InputStream in) throws Exception {
        String line = readLine(in);
        if (line == null || line.isEmpty()) return null;
        int totalBytes = line.length();
        String[] parts = line.split(" ");
        if (parts.length != 3 || !parts[1].startsWith("/")
                || (!"HTTP/1.1".equals(parts[2]) && !"HTTP/1.0".equals(parts[2]))) {
            return null;
        }
        Req r = new Req();
        r.method = parts[0];
        String target = parts[1];
        int q = target.indexOf('?');
        r.path = q < 0 ? target : target.substring(0, q);
        r.hasQuery = q >= 0;
        if (q >= 0) {
            for (String kv : target.substring(q + 1).split("&", -1)) {
                if (kv.isEmpty()) continue;
                int e = kv.indexOf('=');
                String k = dec(e > 0 ? kv.substring(0, e) : kv);
                String v = e > 0 ? dec(kv.substring(e + 1)) : "";
                r.query.put(k, v);
                Integer prev = r.queryCounts.get(k);
                r.queryCounts.put(k, prev == null ? 1 : prev + 1);
            }
        }
        String h;
        int count = 0;
        while ((h = readLine(in)) != null && !h.isEmpty()) {
            totalBytes += h.length() + 2;
            if (totalBytes > MAX_HEADER_BYTES || ++count > MAX_HEADERS) return null;
            if (h.charAt(0) == ' ' || h.charAt(0) == '\t') return null;
            int colon = h.indexOf(':');
            if (colon <= 0) return null;
            String rawKey = h.substring(0, colon);
            if (!rawKey.equals(rawKey.trim())) return null;
            String key = rawKey.toLowerCase(Locale.US);
            if (isSingletonHeader(key) && r.headers.containsKey(key)) return null;
            r.headers.put(key, h.substring(colon + 1).trim());
        }
        if (h == null || r.headers.containsKey("transfer-encoding")) return null;
        String cl = r.headers.get("content-length");
        if (cl != null) {
            if (cl.isEmpty()) return null;
            for (int i = 0; i < cl.length(); i++) {
                char ch = cl.charAt(i);
                if (ch < '0' || ch > '9') return null;
            }
            try {
                r.length = Integer.parseInt(cl);
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return r.length < 0 ? null : r;
    }

    private static boolean readBody(InputStream in, Req r) throws Exception {
        r.body = new byte[r.length];
        int off = 0;
        while (off < r.length) {
            int n = in.read(r.body, off, r.length - off);
            if (n < 0) return false;
            off += n;
        }
        return true;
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

    private static String dec(String s) {
        try {
            return URLDecoder.decode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    private static void send(OutputStream out, int code, String type, byte[] body, String extra, boolean keepAlive) throws Exception {
        String status = code == 200 ? "OK" : code == 400 ? "Bad Request" : code == 401 ? "Unauthorized"
                : code == 403 ? "Forbidden" : code == 404 ? "Not Found" : code == 405 ? "Method Not Allowed"
                : code == 409 ? "Conflict" : code == 413 ? "Payload Too Large"
                : code == 415 ? "Unsupported Media Type" : code == 422 ? "Unprocessable Entity"
                : code == 429 ? "Too Many Requests" : code == 500 ? "Internal Server Error"
                : code == 503 ? "Service Unavailable" : code == 507 ? "Insufficient Storage" : "Error";
        String head = "HTTP/1.1 " + code + " " + status + "\r\n"
                + "Content-Type: " + type + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: " + (extra != null ? extra : "no-store") + "\r\n"
                + "Connection: " + (keepAlive ? "keep-alive\r\nKeep-Alive: timeout=45, max=500" : "close") + "\r\n\r\n";
        byte[] headBytes = head.getBytes(StandardCharsets.US_ASCII);
        byte[] packet = new byte[headBytes.length + body.length];
        System.arraycopy(headBytes, 0, packet, 0, headBytes.length);
        System.arraycopy(body, 0, packet, headBytes.length, body.length);
        out.write(packet);
        out.flush();
    }

    private static void json(OutputStream out, int code, JSONObject o, boolean keepAlive) throws Exception {
        send(out, code, "application/json; charset=utf-8", o.toString().getBytes(StandardCharsets.UTF_8), null, keepAlive);
    }

    private static JSONObject ok() throws Exception {
        return new JSONObject().put("ok", true);
    }

    private static JSONObject err(String msg) throws Exception {
        return new JSONObject().put("ok", false).put("error", msg);
    }

    // ---------------------------------------------------------------- routes

    private void route(Req r, OutputStream out, boolean ka, boolean fromTvd) throws Exception {
        String host = r.headers.getOrDefault("host", "");
        if (!host.matches("\\d{1,3}(\\.\\d{1,3}){3}(:\\d+)?")) {
            send(out, 403, "text/plain", "use the TV's IP address".getBytes(StandardCharsets.UTF_8), null, ka);
            return;
        }
        switch (r.path) {
            case "/":
            case "/index.html":
                send(out, 200, "text/html; charset=utf-8", asset("phone.html"), null, ka);
                return;
            case "/icon.png":
            case "/favicon.ico":
                send(out, 200, "image/png", icon(), "max-age=86400", ka);
                return;
            case "/api/pair":
                json(out, 200, startPairing(r), ka);
                return;
            case "/api/pair/status":
                json(out, 200, pairStatus(param(r, "id"), r.ip), ka);
                return;
            case "/api/pair/otp":
                handlePairOtp(r, out, ka);
                return;
        }
        if (!authorised(r)) {
            json(out, 401, err("not paired"), ka);
            return;
        }
        if (r.path.startsWith("/api/settings/")) {
            handleSettingsApi(r, fromTvd, out, ka);
            return;
        }
        switch (r.path) {
            case "/api/brightness":
                handleBrightness(r, fromTvd, out, ka);
                return;
            case "/api/watchdog":
                handleWatchdog(r, out, ka);
                return;
            case "/api/localsend/start":
            case "/api/localsend/stop": {
                if (!"POST".equals(r.method)) {
                    json(out, 405, err("method not allowed"), ka);
                    return;
                }
                boolean done = LocalSendActivity.control(c, r.path.endsWith("/start"));
                json(out, done ? 200 : 503, done ? ok() : err("Open Home on the TV and try again"), ka);
                return;
            }
            case "/api/unpair":
                unpair(r);
                json(out, 200, ok(), ka);
                return;
            case "/api/state":
                json(out, 200, state(), ka);
                return;
            case "/api/config":
                handleConfig(r, out, ka);
                return;
            case "/api/config/reset": {
                if (!"POST".equals(r.method)) {
                    json(out, 405, err("method not allowed"), ka);
                    return;
                }
                RuntimeConfig.Config def = RuntimeConfig.reset(c);
                invalidateApps();
                json(out, 200, ok().put("roxStudio", true).put("config", RuntimeConfig.toJson(def)), ka);
                return;
            }
            case "/api/open":
                json(out, 200, open(param(r, "app")), ka);
                return;
            case "/api/home":
                runOnMain(() -> c.startActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                        .setPackage(c.getPackageName()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)));
                json(out, 200, ok(), ka);
                return;
            case "/api/input":
                json(out, 200, input(param(r, "name")), ka);
                return;
            case "/api/remote":
                json(out, 200, remoteStatus(), ka);
                return;
            case "/api/volume":
                json(out, 200, handleVolume(r), ka);
                return;
            case "/api/now":
                json(out, 200, new JSONObject(nowPlaying().toString())
                        .put("brightnessState", brightness.snapshot().toJson()), ka);
                return;
            case "/api/ime":
                json(out, 200, imeState(), ka);
                return;
            case "/api/mouse":
                try {
                    int dx = intParam(r, "dx", 0);
                    int dy = intParam(r, "dy", 0);
                    int w = intParam(r, "w", 0);
                    int click = intParam(r, "click", 0);
                    keys.mouse(dx, dy, w, click);
                    json(out, 200, ok(), ka);
                } catch (Exception e) {
                    json(out, 200, err(e.getMessage()).put("remote", remoteStatus()), ka);
                }
                return;
            case "/api/health":
                json(out, 200, health(), ka);
                return;
            case "/api/fix": {
                String act = param(r, "action");
                String p = param(r, "pkg");
                if ("kill_one".equals(act)) {
                    int code = validateKillOnePackage(p);
                    if (code == 400) {
                        json(out, 400, err("Invalid package name"), ka);
                        return;
                    }
                    if (code == 403) {
                        json(out, 403, err("Can't stop protected app"), ka);
                        return;
                    }
                }
                json(out, 200, applyFix(act, p), ka);
                return;
            }
            case "/api/key":
                try {
                    String k = param(r, "k");
                    int n = intParam(r, "n", 1);
                    if (handleDirectVolumeKey(k, n)) {
                        json(out, 200, ok().put("volume", currentVolJson()), ka);
                        return;
                    }
                    keys.press(k, n);
                    json(out, 200, ok(), ka);
                } catch (Exception e) {
                    json(out, 200, err(e.getMessage()).put("remote", remoteStatus()), ka);
                }
                return;
            case "/api/text":
                try {
                    String text = r.query.containsKey("text") ? r.query.get("text") : param(r, "text");
                    keys.type(text);
                    json(out, 200, ok(), ka);
                } catch (Exception e) {
                    json(out, 200, err(e.getMessage()).put("remote", remoteStatus()), ka);
                }
                return;
            case "/api/youtube":
                json(out, 200, youtube(param(r, "url")), ka);
                return;
            case "/api/open_url": {
                String u = param(r, "url");
                if (!isSafeWebUrl(u)) {
                    json(out, 400, err("Only safe http:// or https:// links are allowed"), ka);
                    return;
                }
                json(out, 200, openWebUrl(u), ka);
                return;
            }
            case "/api/play":
                json(out, 200, playDeepLink(param(r, "app"), param(r, "uri"), param(r, "q"),
                        "1".equals(param(r, "play"))), ka);
                return;
            case "/api/ui":
                json(out, 200, uiSnapshot(), ka);
                return;
            case "/api/tap":
                json(out, 200, tapScreen(intParam(r, "x", -1), intParam(r, "y", -1)), ka);
                return;
            case "/api/settings": {
                String qKey = r.query.get("key");
                if ("brightness".equals(qKey) || ("brightness".equals(param(r, "key")))) {
                    handleLegacyBrightness(r, fromTvd, out, ka);
                    return;
                }
                json(out, 200, applyTvSetting(param(r, "key"), param(r, "value")), ka);
                return;
            }
            case "/api/overlay":
                if (!"POST".equals(r.method)) {
                    json(out, 405, err("method not allowed"), ka);
                    return;
                }
                json(out, 200, handleOverlay(r), ka);
                return;
            case "/api/banner":
                byte[] png = banner(param(r, "pkg"));
                if (png == null) send(out, 404, "text/plain", new byte[0], null, ka);
                else send(out, 200, "image/png", png, "max-age=86400", ka);
                return;
            case "/api/photo":
                if ("POST".equals(r.method)) {
                    File f = Wallpapers.add(c, r.body);
                    json(out, 200, f == null ? err("not an image, or the album is full")
                            : ok().put("id", f.getName().replace(".jpg", "")), ka);
                } else {
                    photo(r, out, ka);
                }
                return;
            case "/api/photo/replace":
                File rf = Wallpapers.replace(c, param(r, "id"), r.body);
                json(out, 200, rf == null ? err("photo not found, or not an image") : ok(), ka);
                return;
            case "/api/photo/original":
                json(out, 200, Wallpapers.setOriginal(c, param(r, "id"), r.body) ? ok() : err("photo not found"), ka);
                return;
            case "/api/photo/show":
                boolean shown = Wallpapers.show(c, param(r, "id"));
                json(out, shown ? 200 : 400, shown ? ok() : err("photo not found or failed"), ka);
                return;
            case "/api/photo/delete":
                json(out, 200, Wallpapers.delete(c, param(r, "id")) ? ok() : err("not found"), ka);
                return;
            default:
                send(out, 404, "text/plain", "not found".getBytes(StandardCharsets.UTF_8), null, ka);
        }
    }

    private static int intParam(Req r, String name, int def) {
        try {
            String s = param(r, name);
            return s.isEmpty() ? def : Integer.parseInt(s);
        } catch (Exception e) {
            return def;
        }
    }

    private boolean handleDirectVolumeKey(String k, int n) {
        if (audio == null) return false;
        n = Math.max(1, Math.min(n, 20));
        if ("volup".equals(k)) {
            int cur = audio.getStreamVolume(AudioManager.STREAM_MUSIC);
            int max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, Math.min(max, cur + n), AudioManager.FLAG_SHOW_UI);
            return true;
        }
        if ("voldown".equals(k)) {
            int cur = audio.getStreamVolume(AudioManager.STREAM_MUSIC);
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, Math.max(0, cur - n), AudioManager.FLAG_SHOW_UI);
            return true;
        }
        if ("mute".equals(k)) {
            boolean muted = audio.isStreamMute(AudioManager.STREAM_MUSIC);
            audio.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                    muted ? AudioManager.ADJUST_UNMUTE : AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI);
            return true;
        }
        return false;
    }

    private JSONObject currentVolJson() throws Exception {
        int cur = audio == null ? 0 : audio.getStreamVolume(AudioManager.STREAM_MUSIC);
        int max = audio == null ? 50 : audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        boolean muted = audio != null && audio.isStreamMute(AudioManager.STREAM_MUSIC);
        return ok().put("volume", cur).put("max", max).put("muted", muted);
    }

    private JSONObject handleVolume(Req r) throws Exception {
        if (audio != null && "POST".equals(r.method)) {
            if (!param(r, "v").isEmpty()) {
                int max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                int v = Math.max(0, Math.min(max, intParam(r, "v", 0)));
                audio.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0);
            }
            if (!param(r, "mute").isEmpty()) {
                boolean wantMute = "1".equals(param(r, "mute")) || "true".equalsIgnoreCase(param(r, "mute"));
                audio.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                        wantMute ? AudioManager.ADJUST_MUTE : AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI);
            }
        }
        return currentVolJson();
    }

    private JSONObject nowPlaying() throws Exception {
        long now = SystemClock.uptimeMillis();
        if (cachedNow != null && now - cachedNowAt < 1800) {
            return new JSONObject(cachedNow.toString())
                    .put("volume", audio == null ? 0 : audio.getStreamVolume(AudioManager.STREAM_MUSIC))
                    .put("max", audio == null ? 50 : audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
                    .put("muted", audio != null && audio.isStreamMute(AudioManager.STREAM_MUSIC));
        }
        JSONObject out = currentVolJson().put("active", false).put("playing", false);
        try {
            String dump = dumpsysText("media_session",
                    "dumpsys media_session | grep -E \"package=|state=PlaybackState|metadata:\" | head -n 45");
            String pkg = "", bestPkg = "", title = "", artist = "", bestTitle = "", bestArtist = "";
            int st = 0, bestSt = 0;
            for (String line : dump.split("\n")) {
                String t = line.trim();
                if (t.startsWith("package=")) {
                    pkg = t.substring(8).trim();
                    st = 0; title = ""; artist = "";
                } else if (t.startsWith("state=PlaybackState")) {
                    java.util.regex.Matcher m = java.util.regex.Pattern.compile("state=(\\d+)").matcher(t);
                    if (m.find()) st = Integer.parseInt(m.group(1));
                } else if (t.startsWith("metadata:") && t.contains("description=")) {
                    String desc = t.substring(t.indexOf("description=") + 12).trim();
                    String[] parts = desc.split(", ");
                    title = parts.length > 0 && !"null".equals(parts[0]) ? parts[0].trim() : "";
                    artist = parts.length > 1 && !"null".equals(parts[1]) ? parts[1].trim() : "";
                    if ((st == 3 || st == 6) && !title.isEmpty()) {
                        bestPkg = pkg; bestSt = st; bestTitle = title; bestArtist = artist;
                        break;
                    }
                    if (bestTitle.isEmpty() && st == 2 && !title.isEmpty()) {
                        bestPkg = pkg; bestSt = st; bestTitle = title; bestArtist = artist;
                    }
                }
            }
            if (!bestTitle.isEmpty()) {
                AppRepo.App found = findApp(bestPkg);
                out.put("active", true)
                   .put("playing", bestSt == 3 || bestSt == 6)
                   .put("buffering", bestSt == 6)
                   .put("pkg", bestPkg)
                   .put("app", found != null ? found.label : bestPkg)
                   .put("title", bestTitle)
                   .put("artist", bestArtist);
            }
        } catch (Exception ignored) {
        }
        cachedNow = out;
        cachedNowAt = now;
        return out;
    }

    private JSONObject imeState() throws Exception {
        long now = SystemClock.uptimeMillis();
        if (cachedIme != null && now - cachedImeAt < 850) {
            return cachedIme;
        }
        JSONObject out = ok()
                .put("inputActive", false)
                .put("inputShown", false)
                .put("password", false)
                .put("isSearch", false)
                .put("inputType", "0x0")
                .put("hint", "")
                .put("foregroundPkg", "")
                .put("isFastway", false);
        try {
            String winDump = dumpsysText("window_windows", "dumpsys window windows | grep mCurrentFocus");
            String imePart = dumpsysText("input_method",
                    "dumpsys input_method | grep -E \"mShowRequested=|mWindowVisible=|mCurrentTextBoxAttribute:|mInputEditorInfo:|inputType=|hintText=|imeOptions=\"");
            String dump = winDump + "\n---IME---\n" + imePart;
            String fgPkg = "";
            String imeDump = dump;
            int sep = dump.indexOf("---IME---");
            if (sep >= 0) {
                String winPart = dump.substring(0, sep);
                imeDump = dump.substring(sep + 9);
                java.util.regex.Matcher mWin = java.util.regex.Pattern.compile("u0\\s+([A-Za-z0-9._]+)/").matcher(winPart);
                if (mWin.find()) fgPkg = mWin.group(1);
            }
            boolean shown = false;
            boolean inAttr = false;
            int curInputType = 0;
            int curImeOptions = 0;
            String curInputTypeStr = "0x0";
            String curHint = "";

            for (String raw : imeDump.split("\n")) {
                String t = raw.trim();
                if (t.contains("mInputShown=true") || t.contains("mShowRequested=true") || t.contains("mWindowVisible=true")) {
                    shown = true;
                }
                if (t.startsWith("mCurrentTextBoxAttribute:") || t.startsWith("mInputEditorInfo:")) {
                    inAttr = true;
                    continue;
                }
                if (inAttr && t.startsWith("inputType=")) {
                    java.util.regex.Matcher mType = java.util.regex.Pattern.compile("inputType=(0x[0-9a-fA-F]+|\\d+)").matcher(t);
                    if (mType.find()) {
                        curInputTypeStr = mType.group(1);
                        try {
                            curInputType = curInputTypeStr.startsWith("0x")
                                    ? Integer.parseUnsignedInt(curInputTypeStr.substring(2), 16)
                                    : Integer.parseInt(curInputTypeStr);
                        } catch (Exception ignored) {
                            curInputType = 0;
                        }
                    }
                    java.util.regex.Matcher mOpt = java.util.regex.Pattern.compile("imeOptions=(0x[0-9a-fA-F]+|\\d+)").matcher(t);
                    if (mOpt.find()) {
                        String os = mOpt.group(1);
                        try {
                            curImeOptions = os.startsWith("0x")
                                    ? Integer.parseUnsignedInt(os.substring(2), 16)
                                    : Integer.parseInt(os);
                        } catch (Exception ignored) {
                            curImeOptions = 0;
                        }
                    }
                } else if (inAttr && t.startsWith("hintText=")) {
                    String h = t.substring(9).trim();
                    int sp = h.indexOf(" label=");
                    if (sp >= 0) h = h.substring(0, sp).trim();
                    if (!"null".equals(h) && !h.isEmpty()) curHint = h;
                    inAttr = false;
                } else if (inAttr && !t.startsWith("actionLabel=") && !t.startsWith("initialSelStart=")) {
                    inAttr = false;
                }
            }
            int typeClass = curInputType & 0x0F;
            int variation = curInputType & 0xFF0;
            boolean isPassword = (typeClass == 1 && (variation == 0x80 || variation == 0x90 || variation == 0xE0))
                    || (typeClass == 2 && variation == 0x10);
            boolean isSearch = (curImeOptions & 0xFF) == 3
                    || curHint.toLowerCase(Locale.US).contains("search");
            boolean active = shown || curInputType != 0;
            boolean isFastway = fgPkg.toLowerCase(Locale.US).contains("fastway");
            out.put("inputActive", active)
               .put("inputShown", shown)
               .put("password", isPassword)
               .put("isSearch", isSearch)
               .put("inputType", curInputTypeStr)
               .put("hint", curHint)
               .put("foregroundPkg", fgPkg)
               .put("isFastway", isFastway);
        } catch (Exception ignored) {
        }
        cachedIme = out;
        cachedImeAt = now;
        return out;
    }

    private JSONObject health() throws Exception {
        long memTotal = 0, memAvail = 0;
        try (InputStream in = new FileInputStream("/proc/meminfo")) {
            String mem = new String(readAll(in), StandardCharsets.UTF_8);
            for (String line : mem.split("\n")) {
                String[] p = line.trim().split("\\s+");
                if (p.length >= 2) {
                    if (line.startsWith("MemTotal:")) memTotal = Long.parseLong(p[1]) / 1024;
                    if (line.startsWith("MemAvailable:")) memAvail = Long.parseLong(p[1]) / 1024;
                }
            }
        } catch (Exception ignored) {}
        StatFs sf = new StatFs(Environment.getDataDirectory().getPath());
        long totalMb = (sf.getBlockCountLong() * sf.getBlockSizeLong()) / (1024 * 1024);
        long availMb = (sf.getAvailableBlocksLong() * sf.getBlockSizeLong()) / (1024 * 1024);
        long uptimeSec = SystemClock.elapsedRealtime() / 1000;
        JSONArray running = new JSONArray();
        try {
            String ps = keys.exec("ps -A -o NAME");
            Set<String> seen = new HashSet<>();
            for (String pkg : new String[]{"com.netflix.ninja", "com.amazon.amazonvideo.livingroom", "in.startv.hotstar",
                    "com.google.android.youtube.tv", "com.spotify.tv.android", "com.vzy.one.atv",
                    "com.fastway.fastwaylivetv", "com.nk.live_tv", "org.videolan.vlc"}) {
                if (ps.contains(pkg) && seen.add(pkg)) {
                    AppRepo.App a = findApp(pkg);
                    running.put(new JSONObject().put("pkg", pkg).put("label", a != null ? a.label : pkg));
                }
            }
        } catch (Exception ignored) {}
        return ok()
                .put("memTotalMb", memTotal)
                .put("memAvailMb", memAvail)
                .put("memUsedMb", Math.max(0, memTotal - memAvail))
                .put("storageTotalMb", totalMb)
                .put("storageAvailMb", availMb)
                .put("storageUsedMb", Math.max(0, totalMb - availMb))
                .put("uptimeSec", uptimeSec)
                .put("runningApps", running);
    }

    static int validateKillOnePackage(String pkg) {
        if (TvSettingsController.isProtectedPackage(pkg)) return 403;
        if (!TvSettingsController.isValidPackageName(pkg)) return 400;
        return 0;
    }

    private JSONObject applyFix(String action, String pkg) throws Exception {
        switch (action) {
            case "caches":
                trimCachesWithFallback();
                return ok().put("message", "Cleared app caches");
            case "kill":
                int killed = 0;
                for (String p : new String[]{"com.netflix.ninja", "com.amazon.amazonvideo.livingroom", "in.startv.hotstar",
                        "com.google.android.youtube.tv", "com.spotify.tv.android", "com.vzy.one.atv",
                        "com.fastway.fastwaylivetv", "com.nk.live_tv", "org.videolan.vlc"}) {
                    forceStopWithFallback(p);
                    killed++;
                }
                cachedNowAt = 0;
                return ok().put("message", "Closed " + killed + " background apps");
            case "kill_one": {
                int code = validateKillOnePackage(pkg);
                if (code == 400) return err("Invalid package name");
                if (code == 403) return err("Can't stop protected app");
                if (!forceStopWithFallback(pkg)) return err("Can't stop app");
                cachedNowAt = 0;
                return ok().put("message", "Closed " + pkg);
            }
            case "restart_launcher":
                runOnMain(() -> {
                    Intent i = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                            .setPackage(c.getPackageName()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                    c.startActivity(i);
                });
                return ok().put("message", "Restarted TV Home");
            case "reboot":
                powerWithFallback("reboot", "svc power reboot");
                return ok().put("message", "Rebooting TV…");
            default:
                return err("Unknown action");
        }
    }

    private String dumpsysText(String target, String adbFallback) throws Exception {
        if (tvd != null) {
            TvdClient.Result res = tvd.dumpsys(target);
            if (res.handled && res.ok) return res.body;
        }
        return keys.exec(adbFallback);
    }

    private boolean trimCachesWithFallback() throws Exception {
        if (tvd != null) {
            TvdClient.Result res = tvd.trimCaches();
            if (res.handled) return res.ok;
        }
        keys.exec("pm trim-caches 999G");
        return true;
    }

    private boolean forceStopWithFallback(String pkg) throws Exception {
        if (tvd != null) {
            TvdClient.Result res = tvd.forceStop(pkg);
            if (res.handled) return res.ok;
        }
        keys.exec("am force-stop " + pkg);
        return true;
    }

    private boolean powerWithFallback(String action, String adbFallback) throws Exception {
        if (tvd != null) {
            TvdClient.Result res = tvd.power(action);
            if (res.handled) return res.ok;
        }
        keys.exec(adbFallback);
        return true;
    }

    private boolean bluetoothWithFallback(boolean on) throws Exception {
        String action = on ? "enable" : "disable";
        if (tvd != null) {
            TvdClient.Result res = tvd.bluetooth(action);
            if (res.handled) return res.ok;
        }
        keys.exec("svc bluetooth " + action);
        return true;
    }

    private void handleBrightness(Req r, boolean fromTvd, OutputStream out, boolean ka) throws Exception {
        if (tvdActive && !fromTvd) {
            json(out, 403, err("forbidden"), false);
            return;
        }
        if ("GET".equals(r.method)) {
            if (r.hasQuery || r.length != 0) {
                json(out, 400, err("invalid_request"), false);
                return;
            }
            json(out, 200, brightness.snapshot().toJson(), ka);
            return;
        }
        if ("POST".equals(r.method)) {
            if (r.hasQuery) {
                json(out, 400, err("invalid_request"), false);
                return;
            }
            if (!isJsonContentType(r.headers.get("content-type"))) {
                json(out, 415, err("unsupported_type"), false);
                return;
            }
            if (r.length > BrightnessPolicy.MAX_BODY_BYTES) {
                json(out, 413, err("too_large"), false);
                return;
            }
            BrightnessPolicy.Command cmd = BrightnessPolicy.parseBrightnessBody(r.body);
            if (cmd == null) {
                json(out, 400, err("invalid_request"), false);
                return;
            }
            BrightnessPolicy.Result res = cmd.reset
                    ? brightness.reset(true)
                    : brightness.setPercent(cmd.percent, true);
            if (!res.isOk()) {
                json(out, res.httpCode, err(res.error.isEmpty() ? "unavailable" : res.error), ka);
                return;
            }
            json(out, 200, res.snapshot.toJson(), ka);
            return;
        }
        json(out, 405, err("method_not_allowed"), false);
    }

    static boolean isLegacyBrightnessQueryValid(boolean hasQuery,
                                                Map<String, Integer> counts,
                                                Map<String, String> query) {
        if (!hasQuery || counts == null || query == null) return false;
        if (counts.size() != 2 || query.size() != 2) return false;
        Integer kc = counts.get("key");
        Integer vc = counts.get("value");
        if (kc == null || vc == null || kc != 1 || vc != 1) return false;
        return "brightness".equals(query.get("key"))
                && BrightnessPolicy.parseLegacyQueryByte(query.get("value")) != null;
    }

    static String describeBrightnessMessage(BrightnessPolicy.Snapshot snap) {
        if (snap == null) return "Brightness unavailable";
        if (snap.scope == BrightnessPolicy.Scope.OFF && snap.percent == 100) {
            return "Brightness set to 100%";
        }
        if (snap.scope == BrightnessPolicy.Scope.DEFERRED) {
            return "Brightness saved (" + snap.percent + "% · Applies on Rox Home)";
        }
        if (snap.scope == BrightnessPolicy.Scope.LAUNCHER) {
            return "Brightness set to " + snap.percent + "% (Rox Home)";
        }
        return "Brightness set to " + snap.percent + "%";
    }

    private void handleLegacyBrightness(Req r, boolean fromTvd, OutputStream out, boolean ka) throws Exception {
        if (tvdActive && !fromTvd) {
            json(out, 403, err("forbidden"), false);
            return;
        }
        if (!"POST".equals(r.method)) {
            json(out, 405, err("method_not_allowed"), false);
            return;
        }
        if (r.length != 0 || !isLegacyBrightnessQueryValid(r.hasQuery, r.queryCounts, r.query)) {
            json(out, 400, err("invalid_request"), false);
            return;
        }
        Integer byteVal = BrightnessPolicy.parseLegacyQueryByte(r.query.get("value"));
        if (byteVal == null) {
            json(out, 400, err("invalid_request"), false);
            return;
        }
        BrightnessPolicy.Result res = brightness.setPercent(BrightnessPolicy.byteToPercent(byteVal), true);
        if (!res.isOk()) {
            json(out, res.httpCode, err(res.error.isEmpty() ? "unavailable" : res.error), ka);
            return;
        }
        json(out, 200, ok()
                .put("message", describeBrightnessMessage(res.snapshot))
                .put("brightnessState", res.snapshot.toJson()), ka);
    }

    private static String param(Req r, String name) {
        String v = r.query.get(name);
        if (v == null && r.body.length > 0 && r.body.length < 4096) {
            try {
                JSONObject o = new JSONObject(new String(r.body, StandardCharsets.UTF_8));
                v = o.optString(name, null);
            } catch (Exception ignored) {
            }
        }
        return v == null ? "" : v.trim();
    }

    // ---------------------------------------------------------------- pairing

    static String extractAuthToken(Map<String, String> headers, Map<String, String> query) {
        if (headers != null) {
            String rox = headers.get("x-rox-token");
            if (rox != null && !rox.isEmpty()) return rox;
            String leg = headers.get("x-token");
            if (leg != null && !leg.isEmpty()) return leg;
        }
        if (query != null) {
            String q = query.get("t");
            if (q != null && !q.isEmpty()) return q;
        }
        return null;
    }

    static boolean containsTokenConstantTime(Set<String> tokens, String candidate) {
        if (tokens == null || candidate == null || candidate.isEmpty()) return false;
        byte[] cand = candidate.getBytes(StandardCharsets.UTF_8);
        boolean matched = false;
        for (String stored : tokens) {
            if (stored == null || stored.isEmpty()) continue;
            matched |= MessageDigest.isEqual(cand, stored.getBytes(StandardCharsets.UTF_8));
        }
        return matched;
    }

    private boolean authorised(Req r) {
        String t = extractAuthToken(r.headers, r.query);
        if (t == null || t.isEmpty()) return false;
        return containsTokenConstantTime(prefs.getStringSet("tokens", new HashSet<>()), t);
    }

    /** Revokes the calling phone's token, so "Unpair this phone" really cuts it off. */
    private synchronized void unpair(Req r) {
        String t = extractAuthToken(r.headers, r.query);
        if (t == null || t.isEmpty()) return;
        Set<String> tokens = new HashSet<>(prefs.getStringSet("tokens", new HashSet<>()));
        byte[] cand = t.getBytes(StandardCharsets.UTF_8);
        String toRemove = null;
        for (String stored : tokens) {
            if (stored != null && !stored.isEmpty()
                    && MessageDigest.isEqual(cand, stored.getBytes(StandardCharsets.UTF_8))) {
                toRemove = stored;
            }
        }
        if (toRemove != null && tokens.remove(toRemove)) {
            prefs.edit().putStringSet("tokens", tokens).apply();
            notifyTvdReload();
        }
    }

    private synchronized void handlePairOtp(Req r, OutputStream out, boolean ka) throws Exception {
        if (!"POST".equals(r.method)) {
            json(out, 405, err("method not allowed"), ka);
            return;
        }
        String otp = param(r, "otp");
        QrOtpManager.Result res = SHARED_OTP.verifyAndConsume(otp, r.ip, System.currentTimeMillis());
        if (res == QrOtpManager.Result.RATE_LIMITED) {
            json(out, 429, err("Too many attempts. Generate a new QR code on TV."), ka);
            return;
        }
        if (res != QrOtpManager.Result.OK) {
            json(out, 403, err("Invalid or expired QR code."), ka);
            return;
        }
        String token = randomHex(16);
        Set<String> tokens = new HashSet<>(prefs.getStringSet("tokens", new HashSet<>()));
        tokens.add(token);
        prefs.edit().putStringSet("tokens", tokens).apply();
        notifyTvdReload();
        Runnable cb = onQrPairedListener;
        if (cb != null) runOnMain(cb);
        runOnMain(() -> Toast.makeText(c, "Phone paired via QR", Toast.LENGTH_SHORT).show());
        json(out, 200, ok().put("token", token), ka);
    }

    private synchronized JSONObject startPairing(Req r) throws Exception {
        long now = System.currentTimeMillis();
        Long refused = refusedUntil.get(r.ip);
        if (refused != null && now < refused) return err("Refused on the TV. Try again in a minute.");
        if (request != null && request.state == 0 && now < request.until) {
            if (request.ip.equals(r.ip)) return ok().put("id", request.id);   // same phone, same prompt
            return err("Another phone is asking right now. Try again in a minute.");
        }
        if (now - lastPromptAt < 10_000) return err("Wait a few seconds and try again.");
        if (!PairingPrompt.canShow(c)) {
            return err("The TV can't show the pairing prompt yet: allow \"Display over other apps\" for the launcher (see the README).");
        }
        Request q = new Request();
        q.id = randomHex(16);
        q.ip = r.ip;
        q.until = now + 60_000;
        request = q;
        lastPromptAt = now;
        String device = deviceName(r.headers.getOrDefault("user-agent", "")) + "  ·  " + r.ip;
        runOnMain(() -> {
            PairingPrompt p = prompt;
            if (p == null) {
                p = new PairingPrompt(c);
                prompt = p;
            }
            final PairingPrompt shown = p;
            shown.show(device, allowed -> answer(q, allowed));
            // nobody answered in time: same as "Don't allow"
            main.postDelayed(() -> {
                if (q.state == 0 && request == q && prompt == shown && shown.isShowing()) {
                    shown.dismiss(false);
                }
            }, 60_000);
        });
        return ok().put("id", q.id);
    }

    private synchronized void answer(Request q, boolean allowed) {
        if (q.state != 0) return;
        if (!allowed) {
            q.state = 2;
            if (refusedUntil.size() > 256) refusedUntil.values().removeIf(t -> t < System.currentTimeMillis());
            refusedUntil.put(q.ip, System.currentTimeMillis() + 60_000);
            return;
        }
        q.token = randomHex(16);
        Set<String> tokens = new HashSet<>(prefs.getStringSet("tokens", new HashSet<>()));
        tokens.add(q.token);
        prefs.edit().putStringSet("tokens", tokens).apply();
        notifyTvdReload();
        q.state = 1;
        Toast.makeText(c, "Phone paired", Toast.LENGTH_SHORT).show();
    }

    /** The phone polls this with the id it got; only that phone (same IP) can collect the token. */
    private synchronized JSONObject pairStatus(String id, String ip) throws Exception {
        Request q = request;
        if (q == null || !q.id.equals(id) || !q.ip.equals(ip)) return err("No pairing request. Start again.");
        if (q.state == 1) {
            request = null;   // the token is handed out once
            return ok().put("token", q.token);
        }
        if (q.state == 2) return err("Refused on the TV.");
        if (System.currentTimeMillis() > q.until + 5_000) return err("Nobody answered on the TV. Start again.");
        return ok().put("waiting", true);
    }

    private static String deviceName(String ua) {
        if (ua.contains("iPhone")) return "iPhone";
        if (ua.contains("iPad")) return "iPad";
        if (ua.contains("Android")) return "Android phone";
        if (ua.contains("Macintosh")) return "Mac";
        if (ua.contains("Windows")) return "Windows PC";
        return "A device";
    }

    private String randomHex(int bytes) {
        byte[] b = new byte[bytes];
        rnd.nextBytes(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format(Locale.US, "%02x", x));
        return sb.toString();
    }

    // ---------------------------------------------------------------- remote (trackpad, keyboard)

    /** Ready, or starts connecting in the background (the first time the TV asks to allow it). */
    private JSONObject remoteStatus() throws Exception {
        if (keys.isConnected()) return ok().put("ready", true).put("layout", keys.describe());
        if (!connecting) {
            connecting = true;
            Thread t = new Thread(() -> {
                keys.ready();
                connecting = false;
            }, "adb-connect");
            t.setDaemon(true);
            t.start();
        }
        String e = keys.lastError();
        return ok().put("ready", false)
                .put("message", e != null ? e : "Connecting… if the TV asks \"Allow USB debugging?\", tick Always allow and press OK");
    }

    // ---------------------------------------------------------------- actions

    private synchronized void invalidateApps() {
        apps = null;
        appsAt = 0;
        bannerPng.clear();
    }

    private void handleWatchdog(Req r, OutputStream out, boolean ka) throws Exception {
        if (!r.query.isEmpty()) {
            json(out, 400, HomeWatchdog.errorJson("invalid_request"), ka);
            return;
        }
        if ("GET".equals(r.method)) {
            if (r.length != 0) {
                json(out, 400, HomeWatchdog.errorJson("invalid_request"), ka);
                return;
            }
            HomeWatchdog.Reply rep = watchdog.status();
            json(out, rep.code, rep.body, ka);
            return;
        }
        if ("POST".equals(r.method)) {
            if (!isJsonContentType(r.headers.get("content-type"))) {
                json(out, 415, HomeWatchdog.errorJson("unsupported_type"), ka);
                return;
            }
            if (r.length > MAX_WATCHDOG_BODY) {
                json(out, 413, HomeWatchdog.errorJson("too_large"), ka);
                return;
            }
            Boolean desired = parseWatchdogBody(r.body);
            if (desired == null) {
                json(out, 400, HomeWatchdog.errorJson("invalid_request"), ka);
                return;
            }
            HomeWatchdog.Reply rep = watchdog.setEnabled(desired);
            json(out, rep.code, rep.body, ka);
            return;
        }
        json(out, 405, HomeWatchdog.errorJson("method_not_allowed"), ka);
    }

    private void handleConfig(Req r, OutputStream out, boolean ka) throws Exception {
        if ("GET".equals(r.method)) {
            RuntimeConfig.Config cur = RuntimeConfig.load(c);
            RuntimeConfig.Config def = RuntimeConfig.defaults(c);
            json(out, 200, ok()
                    .put("hasOverride", RuntimeConfig.hasOverride(c))
                    .put("roxStudio", true)
                    .put("config", RuntimeConfig.toJson(cur))
                    .put("defaults", RuntimeConfig.toJson(def)), ka);
            return;
        }
        if ("POST".equals(r.method)) {
            if (r.body.length > RuntimeConfig.MAX_BYTES) {
                json(out, 413, err("config too large"), ka);
                return;
            }
            if (r.body.length == 0) {
                json(out, 400, err("empty JSON body"), ka);
                return;
            }
            JSONObject parsed = RuntimeConfig.parseStrictObject(new String(r.body, StandardCharsets.UTF_8));
            if (parsed == null) {
                json(out, 400, err("invalid JSON object"), ka);
                return;
            }
            RuntimeConfig.Config saved = RuntimeConfig.save(c, parsed);
            if (saved == null) {
                json(out, 500, err("failed to save config"), ka);
                return;
            }
            invalidateApps();
            json(out, 200, ok().put("roxStudio", true).put("config", RuntimeConfig.toJson(saved)), ka);
            return;
        }
        json(out, 405, err("method not allowed"), ka);
    }

    private synchronized AppRepo.Result apps() {
        if (apps == null || System.currentTimeMillis() - appsAt > 60_000) {
            apps = AppRepo.load(c);
            appsAt = System.currentTimeMillis();
            bannerPng.clear();
        }
        return apps;
    }

    private JSONObject state() throws Exception {
        JSONObject o = ok();
        AppRepo.Result r = apps();
        JSONArray a = new JSONArray();
        for (AppRepo.App app : r.dock) a.put(new JSONObject().put("pkg", app.pkg).put("label", app.label).put("dock", true));
        for (AppRepo.App app : r.grid) a.put(new JSONObject().put("pkg", app.pkg).put("label", app.label));
        o.put("apps", a);
        JSONArray in = new JSONArray();
        for (InputsMenu.Item it : InputsMenu.list(c)) in.put(new JSONObject().put("label", it.label).put("connected", it.connected));
        o.put("inputs", in);
        JSONArray ph = new JSONArray();
        for (File f : Wallpapers.userPhotos(c)) ph.put(new JSONObject().put("id", f.getName().replace(".jpg", "")));
        o.put("photos", ph);
        o.put("maxPhotos", Wallpapers.MAX_PHOTOS);
        try {
            String vn = c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
            if (vn != null && !vn.isEmpty()) o.put("version", vn);
        } catch (Exception ignored) {
        }
        String tvdVer = tvdActive && tvd != null ? tvd.tvdVersion() : "";
        o.put("tvdVersion", tvdVer);
        return o;
    }

    /** Matches a package name, or any part of an app's name ("netflix", "prime", "live tv"). */
    private AppRepo.App findApp(String q) {
        String needle = q.toLowerCase(Locale.US).replace(" ", "");
        if (needle.isEmpty()) return null;
        AppRepo.Result r = apps();
        AppRepo.App best = null;
        for (List<AppRepo.App> list : java.util.Arrays.asList(r.dock, r.grid)) {
            for (AppRepo.App a : list) {
                if (a.pkg.equalsIgnoreCase(q)) return a;
                String label = a.label.toLowerCase(Locale.US).replace(" ", "");
                if (label.equals(needle)) return a;
                if (best == null && (label.contains(needle) || a.pkg.toLowerCase(Locale.US).contains(needle))) best = a;
            }
        }
        return best;
    }

    private JSONObject open(String q) throws Exception {
        AppRepo.App a = findApp(q);
        if (a == null) return err("no app called " + q);
        Intent i = AppRepo.launchIntent(c.getPackageManager(), a);
        runOnMain(() -> c.startActivity(i));
        return ok().put("opened", a.label);
    }

    private JSONObject input(String q) throws Exception {
        String needle = q.toLowerCase(Locale.US).replace(" ", "");
        for (InputsMenu.Item it : InputsMenu.list(c)) {
            if (it.label.toLowerCase(Locale.US).replace(" ", "").equals(needle) && it.intent != null) {
                runOnMain(() -> c.startActivity(it.intent));
                return ok().put("opened", it.label);
            }
        }
        return err("no input called " + q);
    }

    static boolean isSafeWebUrl(String url) {
        if (url == null || url.isEmpty() || url.length() > 2048) return false;
        if (url.contains("&&")) return false;
        for (int i = 0; i < url.length(); i++) {
            char ch = url.charAt(i);
            if (ch < 0x20 || ch == 0x7F || Character.isWhitespace(ch)) return false;
            if (ch == '`' || ch == '$' || ch == ';' || ch == '|' || ch == '<' || ch == '>'
                    || ch == '\\' || ch == '"' || ch == '\'') {
                return false;
            }
        }
        try {
            java.net.URI uri = new java.net.URI(url);
            String scheme = uri.getScheme();
            if (scheme == null) return false;
            String sl = scheme.toLowerCase(Locale.US);
            if (!"http".equals(sl) && !"https".equals(sl)) return false;
            if (uri.getRawUserInfo() != null) return false;
            String host = uri.getHost();
            return host != null && !host.isEmpty();
        } catch (Exception e) {
            return false;
        }
    }

    /** Opens a validated http/https URL in mrowser (preferred) or the TV's default browser. */
    private JSONObject openWebUrl(String url) throws Exception {
        Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        String browser = "default";
        try {
            c.getPackageManager().getPackageInfo("net.mrowser", 0);
            Intent mrowserIntent = new Intent(Intent.ACTION_VIEW, Uri.parse(url))
                    .setPackage("net.mrowser")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if (mrowserIntent.resolveActivity(c.getPackageManager()) != null) {
                i = mrowserIntent;
                browser = "net.mrowser";
            }
        } catch (Exception ignored) {
        }
        if (i.resolveActivity(c.getPackageManager()) == null) {
            return err("No browser installed on TV");
        }
        final Intent launch = i;
        runOnMain(() -> c.startActivity(launch));
        return ok().put("url", url).put("browser", browser);
    }

    /** Plays a YouTube link (watch, youtu.be, shorts) in the TV's YouTube app. */
    private JSONObject youtube(String url) throws Exception {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?:v=|youtu\\.be/|shorts/|embed/|live/)([A-Za-z0-9_-]{11})").matcher(url);
        if (!m.find()) return err("not a YouTube link");
        Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/watch?v=" + m.group(1)))
                .setPackage("com.google.android.youtube.tv").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        runOnMain(() -> c.startActivity(i));
        return ok();
    }

    /** Opens a deep-link URI or native search/play intent inside Spotify, YouTube, Hotstar, Prime, etc. */
    private JSONObject playDeepLink(String appQuery, String rawUri, String q, boolean autoPlay) throws Exception {
        String pkg = resolveMediaPkg(appQuery);
        if (pkg.isEmpty()) return err("unsupported media app");
        Intent i;
        if (!rawUri.isEmpty()) {
            Uri u = Uri.parse(rawUri);
            String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.US);
            if (!("https".equals(scheme) || "http".equals(scheme) || "spotify".equals(scheme)
                    || "vnd.youtube".equals(scheme) || "vnd.youtube.launch".equals(scheme))) {
                return err("unsupported URI scheme");
            }
            i = new Intent(Intent.ACTION_VIEW, u).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        } else if (!q.isEmpty()) {
            if ("com.spotify.tv.android".equals(pkg)) {
                String enc = java.net.URLEncoder.encode(q, "UTF-8").replace("+", "%20");
                i = new Intent(Intent.ACTION_VIEW, Uri.parse("spotify:search:" + enc))
                        .setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            } else if ("com.google.android.youtube.tv".equals(pkg)) {
                i = new Intent(android.provider.MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)
                        .putExtra(android.app.SearchManager.QUERY, q)
                        .setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            } else if ("in.startv.hotstar".equals(pkg)) {
                i = new Intent(Intent.ACTION_VIEW,
                        Uri.parse("https://www.hotstar.com/in/explore?search_query=" + java.net.URLEncoder.encode(q, "UTF-8")))
                        .setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            } else {
                AppRepo.App found = findApp(appQuery);
                if (found == null) return err("no app called " + appQuery);
                i = AppRepo.launchIntent(c.getPackageManager(), found);
            }
        } else {
            return err("missing uri or query");
        }
        try {
            if (i.resolveActivity(c.getPackageManager()) == null) {
                AppRepo.App found = findApp(appQuery);
                if (found == null) return err("app cannot handle link");
                i = AppRepo.launchIntent(c.getPackageManager(), found);
            }
            final Intent launch = i;
            runOnMain(() -> c.startActivity(launch));
            if (autoPlay && ("spotify".equalsIgnoreCase(appQuery) || "com.spotify.tv.android".equals(pkg)) && !rawUri.isEmpty()) {
                pool.execute(() -> {
                    try {
                        Thread.sleep(2400);
                        JSONObject now = nowPlaying();
                        if (!now.optBoolean("playing", false)) {
                            keys.press("playpause", 1);
                        }
                    } catch (Exception ignored) {
                    }
                });
            }
            return ok().put("pkg", pkg).put("autoPlay", autoPlay);
        } catch (Exception e) {
            return err(e.getMessage() != null ? e.getMessage() : "couldn't start playback");
        }
    }

    private String resolveMediaPkg(String appQuery) {
        String a = appQuery == null ? "" : appQuery.toLowerCase(Locale.US).trim();
        if (a.contains("spotify")) return "com.spotify.tv.android";
        if (a.contains("youtube") || a.equals("yt")) return "com.google.android.youtube.tv";
        if (a.contains("hotstar")) return "in.startv.hotstar";
        if (a.contains("prime") || a.contains("amazon")) return "com.amazon.amazonvideo.livingroom";
        if (a.contains("netflix")) return "com.netflix.ninja";
        if (a.contains("vzy")) return "com.vzy.one.atv";
        if (a.contains("vlc")) return "org.videolan.vlc";
        AppRepo.App found = findApp(a);
        return found != null ? found.pkg : "";
    }

    private int[] screenSize() {
        int w = cachedScreenW, h = cachedScreenH;
        if (w > 0 && h > 0) return new int[]{w, h};
        try {
            android.view.WindowManager wm = (android.view.WindowManager) c.getSystemService(Context.WINDOW_SERVICE);
            if (wm != null) {
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    android.graphics.Rect bounds = wm.getMaximumWindowMetrics().getBounds();
                    if (bounds.width() > 0 && bounds.height() > 0) {
                        cachedScreenW = bounds.width();
                        cachedScreenH = bounds.height();
                        return new int[]{cachedScreenW, cachedScreenH};
                    }
                } else {
                    android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
                    wm.getDefaultDisplay().getRealMetrics(dm);
                    if (dm.widthPixels > 0 && dm.heightPixels > 0) {
                        cachedScreenW = dm.widthPixels;
                        cachedScreenH = dm.heightPixels;
                        return new int[]{cachedScreenW, cachedScreenH};
                    }
                }
            }
        } catch (Exception ignored) {
        }
        try {
            int[] parsed = parseWmSize(keys.exec("wm size"));
            if (parsed != null) {
                cachedScreenW = parsed[0];
                cachedScreenH = parsed[1];
                return parsed;
            }
        } catch (Exception ignored) {
        }
        return new int[]{1280, 720};
    }

    private static int[] parseWmSize(String output) {
        if (output == null || output.isEmpty()) return null;
        int[] physical = null;
        int[] overrideSz = null;
        for (String raw : output.split("\\r?\\n")) {
            String line = raw.trim();
            boolean isOverride;
            String val;
            if (line.startsWith("Override size:")) {
                isOverride = true;
                val = line.substring("Override size:".length()).trim();
            } else if (line.startsWith("Physical size:")) {
                isOverride = false;
                val = line.substring("Physical size:".length()).trim();
            } else {
                continue;
            }
            String[] parts = val.split("x");
            if (parts.length != 2) continue;
            try {
                int pw = Integer.parseInt(parts[0].trim());
                int ph = Integer.parseInt(parts[1].trim());
                if (pw > 0 && ph > 0) {
                    if (isOverride) overrideSz = new int[]{pw, ph};
                    else physical = new int[]{pw, ph};
                }
            } catch (NumberFormatException ignored) {
            }
        }
        return overrideSz != null ? overrideSz : physical;
    }

    static String parseFocusedPkg(String win) {
        if (win == null || win.isEmpty()) return "";
        String[] needles = {"mCurrentFocus", "mFocusedApp"};
        java.util.regex.Pattern p = java.util.regex.Pattern.compile("u0\\s+([A-Za-z0-9._]+)/");
        String[] lines = win.split("\\r?\\n");
        for (String needle : needles) {
            for (String line : lines) {
                if (!line.contains(needle)) continue;
                java.util.regex.Matcher m = p.matcher(line);
                if (m.find()) return m.group(1);
            }
        }
        return "";
    }

    static String shortResourceId(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty()) return "";
        int slash = s.lastIndexOf('/');
        String tail = slash >= 0 ? s.substring(slash + 1).trim() : s;
        if (tail.isEmpty() || "0_resource_name_obfuscated".equals(tail)) return "";
        return tail.length() > 32 ? tail.substring(0, 32) : tail;
    }

    /** Compact screen-reading snapshot for the AI agent (top 60 visible/clickable/focused UI nodes). */
    private JSONObject uiSnapshot() throws Exception {
        int[] sz = screenSize();
        JSONObject out = ok()
                .put("secure", false)
                .put("pkg", "")
                .put("width", sz[0])
                .put("height", sz[1])
                .put("nodes", new JSONArray());
        try {
            String win = keys.exec("dumpsys window windows | grep -E \"mCurrentFocus|mFocusedApp\"");
            String fgPkg = parseFocusedPkg(win);
            if (fgPkg.isEmpty()) {
                String winFallback = keys.exec("dumpsys window | grep -E \"mCurrentFocus|mFocusedApp\"");
                fgPkg = parseFocusedPkg(winFallback);
            }
            if (!fgPkg.isEmpty()) out.put("pkg", fgPkg);

            String dumpOut;
            Future<String> dumpFuture = uiDumpPool.submit(() ->
                    keys.exec("rm -f /data/local/tmp/ai_ui.xml; uiautomator dump /data/local/tmp/ai_ui.xml 2>&1; cat /data/local/tmp/ai_ui.xml 2>/dev/null"));
            try {
                dumpOut = dumpFuture.get(4, TimeUnit.SECONDS);
            } catch (TimeoutException te) {
                dumpFuture.cancel(true);
                return out.put("secure", true).put("timeout", true);
            }
            if (dumpOut == null || dumpOut.contains("ERROR:") || !dumpOut.contains("<node")) {
                return out.put("secure", true);
            }
            JSONArray nodes = new JSONArray();
            java.util.regex.Pattern np = java.util.regex.Pattern.compile("<node\\b[^>]+>");
            java.util.regex.Matcher nm = np.matcher(dumpOut);
            java.util.regex.Pattern bp = java.util.regex.Pattern.compile("bounds=\"\\[(\\d+),(\\d+)\\]\\[(\\d+),(\\d+)\\]\"");
            while (nm.find() && nodes.length() < 60) {
                String tag = nm.group(0);
                String text = xmlAttr(tag, "text");
                String desc = xmlAttr(tag, "content-desc");
                String resId = shortResourceId(xmlAttr(tag, "resource-id"));
                boolean clickable = "true".equals(xmlAttr(tag, "clickable"));
                boolean focused = "true".equals(xmlAttr(tag, "focused"));
                if (text.isEmpty() && desc.isEmpty() && !clickable && !focused) continue;
                java.util.regex.Matcher bm = bp.matcher(tag);
                if (!bm.find()) continue;
                int x1 = Integer.parseInt(bm.group(1)), y1 = Integer.parseInt(bm.group(2));
                int x2 = Integer.parseInt(bm.group(3)), y2 = Integer.parseInt(bm.group(4));
                if (x2 <= x1 || y2 <= y1) continue;
                JSONObject o = new JSONObject();
                if (!text.isEmpty()) o.put("t", text.length() > 64 ? text.substring(0, 64) : text);
                if (!desc.isEmpty() && !desc.equals(text)) o.put("d", desc.length() > 48 ? desc.substring(0, 48) : desc);
                if (!resId.isEmpty()) o.put("id", resId);
                o.put("x", (x1 + x2) / 2).put("y", (y1 + y2) / 2);
                if (clickable) o.put("c", true);
                if (focused) o.put("f", true);
                nodes.put(o);
            }
            out.put("nodes", nodes);
        } catch (Exception e) {
            out.put("error", e.getMessage());
        }
        return out;
    }

    private JSONObject handleOverlay(Req r) throws Exception {
        StatusOverlay.Spec spec = parseOverlaySpec(
                param(r, "mode"), param(r, "title"), param(r, "detail"), param(r, "pct"), param(r, "text"));
        if (spec == null) return err("invalid mode");
        if (StatusOverlay.MODE_CLEAR.equals(spec.mode)) {
            overlay.clear();
            return ok().put("shown", false);
        }
        boolean shown = overlay.show(spec);
        return ok().put("shown", shown);
    }

    static StatusOverlay.Spec parseOverlaySpec(String mode, String title, String detail, String pctRaw, String text) {
        String m = mode == null ? "" : mode.trim().toLowerCase(Locale.US);
        if (!StatusOverlay.MODE_SETUP.equals(m)
                && !StatusOverlay.MODE_AI.equals(m)
                && !StatusOverlay.MODE_CLEAR.equals(m)) {
            return null;
        }
        String cleanTitle = sanitizeOverlayText(title, 48);
        String cleanDetail = sanitizeOverlayText(detail, 96);
        String cleanText = sanitizeOverlayText(text, 64);
        int pct = -1;
        if (pctRaw != null && !pctRaw.trim().isEmpty()) {
            try {
                pct = Math.max(0, Math.min(100, Integer.parseInt(pctRaw.trim())));
            } catch (NumberFormatException ignored) {
                pct = -1;
            }
        }
        return new StatusOverlay.Spec(m, cleanTitle, cleanDetail, pct, cleanText);
    }

    static String sanitizeOverlayText(String raw, int maxLen) {
        if (raw == null || raw.isEmpty() || maxLen <= 0) return "";
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), maxLen));
        boolean prevSpace = true;
        for (int i = 0; i < raw.length() && sb.length() < maxLen; i++) {
            char ch = raw.charAt(i);
            if (ch < 0x20 || ch == 0x7F || ch == ' ') {
                if (!prevSpace) {
                    sb.append(' ');
                    prevSpace = true;
                }
            } else {
                sb.append(ch);
                prevSpace = false;
            }
        }
        return sb.toString().trim();
    }

    private static String xmlAttr(String tag, String attr) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\s" + attr + "=\"([^\"]*)\"").matcher(tag);
        if (!m.find()) return "";
        return m.group(1).replace("&amp;", "&").replace("&quot;", "\"").replace("&lt;", "<").replace("&gt;", ">").trim();
    }

    private JSONObject tapScreen(int x, int y) throws Exception {
        if (x < 0 || y < 0) return err("invalid coordinates");
        int[] sz = screenSize();
        x = Math.max(0, Math.min(sz[0], x));
        y = Math.max(0, Math.min(sz[1], y));
        keys.exec("input tap " + x + " " + y);
        return ok().put("x", x).put("y", y);
    }

    private void handleSettingsApi(Req r, boolean fromTvd, OutputStream out, boolean ka) throws Exception {
        if (r.body.length > BrightnessPolicy.MAX_DISPLAY_BODY_BYTES) {
            json(out, 413, err("too_large"), false);
            return;
        }
        if ("/api/settings/display".equals(r.path)
                && (BrightnessPolicy.mentionsBrightnessKey(r.body) || r.query.containsKey("brightness"))) {
            if (tvdActive && !fromTvd) {
                json(out, 403, err("forbidden"), false);
                return;
            }
            if (!"POST".equals(r.method)) {
                json(out, 405, err("method_not_allowed"), false);
                return;
            }
            if (r.hasQuery) {
                json(out, 400, err("invalid_request"), false);
                return;
            }
            if (!isJsonContentType(r.headers.get("content-type"))) {
                json(out, 415, err("unsupported_type"), false);
                return;
            }
            Integer strictVal = BrightnessPolicy.parseDisplayBrightnessBody(r.body);
            if (strictVal == null) {
                json(out, 400, err("invalid_request"), false);
                return;
            }
            JSONObject strictObj = new JSONObject().put("brightness", strictVal);
            TvSettingsController.Reply rep = settingsCtrl.handle(r.method, r.path, strictObj);
            json(out, rep.httpCode, rep.body, ka);
            return;
        }
        JSONObject payload;
        if (r.body.length > 0) {
            String raw = new String(r.body, StandardCharsets.UTF_8).trim();
            if (raw.isEmpty()) {
                payload = new JSONObject();
            } else {
                try {
                    payload = new JSONObject(raw);
                } catch (Exception e) {
                    json(out, 400, err("invalid json"), ka);
                    return;
                }
            }
        } else {
            payload = new JSONObject();
            for (Map.Entry<String, String> e : r.query.entrySet()) {
                payload.put(e.getKey(), e.getValue());
            }
        }
        TvSettingsController.Reply rep = settingsCtrl.handle(r.method, r.path, payload);
        json(out, rep.httpCode, rep.body, ka);
    }

    private JSONObject applyTvSetting(String key, String value) throws Exception {
        switch (key) {
            case "sleep_timer": {
                int mins = 0;
                try { mins = Integer.parseInt(value); } catch (Exception ignored) {}
                mins = Math.max(0, Math.min(240, mins));
                if (sleepTimerTask != null) main.removeCallbacks(sleepTimerTask);
                if (mins == 0) {
                    sleepTimerTask = null;
                    return ok().put("message", "Sleep timer cancelled");
                }
                final int m = mins;
                sleepTimerTask = () -> pool.execute(() -> {
                    try { powerWithFallback("sleep", "input keyevent KEYCODE_SLEEP"); } catch (Exception ignored) {}
                });
                main.postDelayed(sleepTimerTask, mins * 60_000L);
                return ok().put("message", "TV will sleep in " + m + " min");
            }
            case "sleep_now":
                powerWithFallback("sleep", "input keyevent KEYCODE_SLEEP");
                return ok().put("message", "Putting TV to sleep");
            case "wake":
                powerWithFallback("wake", "input keyevent KEYCODE_WAKEUP");
                return ok().put("message", "Waking TV");
            case "bluetooth": {
                boolean on = "1".equals(value) || "true".equalsIgnoreCase(value) || "on".equalsIgnoreCase(value);
                bluetoothWithFallback(on);
                return ok().put("message", "Bluetooth " + (on ? "enabled" : "disabled"));
            }
            case "wifi_settings":
                openSettingsAction(android.provider.Settings.ACTION_WIFI_SETTINGS);
                return ok().put("message", "Opened Wi-Fi settings");
            case "bt_settings":
                openSettingsAction(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS);
                return ok().put("message", "Opened Bluetooth settings");
            case "display_settings":
                openSettingsAction(android.provider.Settings.ACTION_DISPLAY_SETTINGS);
                return ok().put("message", "Opened Display settings");
            case "sound_settings":
                openSettingsAction(android.provider.Settings.ACTION_SOUND_SETTINGS);
                return ok().put("message", "Opened Sound settings");
            case "app_settings":
                openSettingsAction(android.provider.Settings.ACTION_APPLICATION_SETTINGS);
                return ok().put("message", "Opened Apps settings");
            case "settings":
                openSettingsAction(android.provider.Settings.ACTION_SETTINGS);
                return ok().put("message", "Opened TV Settings");
            default:
                return err("unknown setting " + key);
        }
    }

    private void openSettingsAction(String action) {
        runOnMain(() -> {
            try {
                c.startActivity(new Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (Exception ignored) {
            }
        });
    }

    private void photo(Req r, OutputStream out, boolean ka) throws Exception {
        String id = param(r, "id");
        File f = "1".equals(param(r, "orig")) ? Wallpapers.original(c, id) : Wallpapers.photo(c, id);
        if (f == null) {
            send(out, 404, "text/plain", new byte[0], null, ka);
            return;
        }
        byte[] data;
        try (InputStream in = new FileInputStream(f)) {
            data = readAll(in);
        }
        // ids stay the same when a photo is re-framed, so don't let the phone cache it
        send(out, 200, "image/jpeg", data, null, ka);
    }

    private synchronized byte[] banner(String pkg) {
        byte[] cached = bannerPng.get(pkg);
        if (cached != null) return cached;
        AppRepo.Result r = apps();
        for (List<AppRepo.App> list : java.util.Arrays.asList(r.dock, r.grid)) {
            for (AppRepo.App a : list) {
                if (a.pkg.equals(pkg) && a.banner != null) {
                    ByteArrayOutputStream bo = new ByteArrayOutputStream();
                    a.banner.compress(Bitmap.CompressFormat.PNG, 100, bo);
                    bannerPng.put(pkg, bo.toByteArray());
                    return bo.toByteArray();
                }
            }
        }
        return null;
    }

    // ---------------------------------------------------------------- Rust tvd helpers

    private boolean tvdSecretOk(Req r) {
        String got = r.headers.get("x-tvd-secret");
        if (got == null || got.length() != tvdSecret.length()) return false;
        int diff = 0;
        for (int i = 0; i < got.length(); i++) diff |= got.charAt(i) ^ tvdSecret.charAt(i);
        return diff == 0;
    }

    private int pingTvdStatus() {
        TvdClient.PingInfo info = tvd.probe(true);
        return info.status;
    }

    private void notifyTvdReload() {
        if (!tvdActive) return;
        pool.execute(() -> {
            Socket s = null;
            try {
                s = new Socket();
                s.connect(new InetSocketAddress("127.0.0.1", PORT), 400);
                s.setSoTimeout(800);
                String req = "POST /internal/reload-tokens HTTP/1.1\r\nHost: 127.0.0.1:" + PORT
                        + "\r\nX-Tvd-Secret: " + tvdSecret + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
                s.getOutputStream().write(req.getBytes(StandardCharsets.US_ASCII));
                s.getOutputStream().flush();
            } catch (Exception ignored) {
            } finally {
                try { if (s != null) s.close(); } catch (Exception ignored) {}
            }
        });
    }

    // ---------------------------------------------------------------- helpers

    private void runOnMain(Runnable r) {
        main.post(() -> {
            try {
                r.run();
            } catch (Exception ignored) {
            }
        });
    }

    private byte[] asset(String name) throws Exception {
        try (InputStream in = c.getAssets().open(name)) {
            return readAll(in);
        }
    }

    private static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[16 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        return bo.toByteArray();
    }

    /** Home-screen icon for "Add to Home Screen" on the iPhone: a white TV on black. */
    private static byte[] icon() {
        int s = 180;
        Bitmap b = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(b);
        cv.drawColor(Color.BLACK);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(Color.WHITE);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(10);
        cv.drawRoundRect(new RectF(34, 46, 146, 116), 14, 14, p);
        p.setStrokeCap(Paint.Cap.ROUND);
        cv.drawLine(70, 140, 110, 140, p);
        p.setStyle(Paint.Style.FILL);
        p.setColor(0xFFFF3B30);
        cv.drawCircle(90, 81, 12, p);
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        b.compress(Bitmap.CompressFormat.PNG, 100, bo);
        return bo.toByteArray();
    }
}
