package com.rox.controller.tv;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Loopback-only HTTP client for the native Rust {@code tvd} daemon's typed {@code /internal/*}
 * shell primitives (authenticated with {@code X-Tvd-Secret}).
 * <p>
 * Falls back cleanly ({@link Result#unhandled()}) when {@code tvd} is absent, older (HTTP 404),
 * or unreachable, while preserving HTTP 400/403 policy rejections ({@link Result#handled}).
 */
final class TvdClient {
    interface Transport {
        HttpResp call(String method, String path, String jsonBody, String secret, int port) throws IOException;
    }

    interface StreamTransport {
        HttpResp upload(String path, Map<String, String> headers, long contentLength,
                        InputStream body, int port, Consumer<Socket> tracker) throws IOException;
    }

    static final class HttpResp {
        final int code;
        final String body;
        final boolean uncertain;

        HttpResp(int code, String body) {
            this(code, body, false);
        }

        HttpResp(int code, String body, boolean uncertain) {
            this.code = code;
            this.body = body == null ? "" : body;
            this.uncertain = uncertain;
        }
    }

    static final class Result {
        final boolean handled;
        final boolean ok;
        final int code;
        final String body;
        final boolean uncertain;

        Result(boolean handled, boolean ok, int code, String body) {
            this(handled, ok, code, body, false);
        }

        Result(boolean handled, boolean ok, int code, String body, boolean uncertain) {
            this.handled = handled;
            this.ok = ok;
            this.code = code;
            this.body = body == null ? "" : body;
            this.uncertain = uncertain;
        }

        static Result unhandled() {
            return new Result(false, false, 0, "", false);
        }

        static Result uncertain() {
            return new Result(true, false, -1, "{\"ok\":false,\"error\":\"uncertain\"}", true);
        }
    }

    static final class PingInfo {
        final int status;
        final boolean reachable;
        final String version;
        final boolean shellOps;
        final boolean homeWatchdog;
        final boolean storageSave;
        final boolean brightnessV1;
        final boolean validDaemon;

        PingInfo(int status, boolean reachable, String version, boolean shellOps) {
            this(status, reachable, version, shellOps, false, false, false, false);
        }

        PingInfo(int status, boolean reachable, String version, boolean shellOps,
                 boolean homeWatchdog, boolean storageSave, boolean validDaemon) {
            this(status, reachable, version, shellOps, homeWatchdog, storageSave, false, validDaemon);
        }

        PingInfo(int status, boolean reachable, String version, boolean shellOps,
                 boolean homeWatchdog, boolean storageSave, boolean brightnessV1, boolean validDaemon) {
            this.status = status;
            this.reachable = reachable;
            this.version = version == null ? "" : version;
            this.shellOps = shellOps;
            this.homeWatchdog = homeWatchdog;
            this.storageSave = storageSave;
            this.brightnessV1 = brightnessV1;
            this.validDaemon = validDaemon;
        }
    }

    private static volatile TvdClient shared;

    static void setShared(TvdClient client) {
        shared = client;
    }

    static TvdClient shared() {
        return shared;
    }

    private final int port;
    private final String secret;
    private final Transport transport;
    private final StreamTransport streamTransport;
    private final long probeCacheMs;

    private volatile boolean hybridActive;
    private volatile long lastProbeAtMs;
    private volatile PingInfo lastPing = new PingInfo(0, false, "", false);

    TvdClient(int port, String secret) {
        this(port, secret, TvdClient::socketCall, TvdClient::socketUpload, 10_000L);
    }

    TvdClient(int port, String secret, Transport transport, long probeCacheMs) {
        this(port, secret, transport, TvdClient::socketUpload, probeCacheMs);
    }

    TvdClient(int port, String secret, Transport transport, StreamTransport streamTransport, long probeCacheMs) {
        this.port = port;
        this.secret = secret == null ? "" : secret;
        this.transport = transport;
        this.streamTransport = streamTransport;
        this.probeCacheMs = probeCacheMs;
    }

    void setHybridActive(boolean active) {
        this.hybridActive = active;
        if (!active) markDown();
    }

    boolean isHybridActive() {
        return hybridActive;
    }

    PingInfo probe() {
        return probe(false);
    }

    PingInfo probe(boolean force) {
        long now = System.currentTimeMillis();
        if (!force && lastProbeAtMs > 0 && (now - lastProbeAtMs) < probeCacheMs) {
            return lastPing;
        }
        try {
            HttpResp resp = transport.call("GET", "/internal/ping", null, secret, port);
            String ver = "";
            boolean shellOps = false;
            boolean homeWatchdog = false;
            boolean storageSave = false;
            boolean brightnessV1 = false;
            boolean validDaemon = false;
            if (resp.code == 200) {
                try {
                    JSONObject o = new JSONObject(resp.body);
                    ver = o.optString("version", "").trim();
                    Object okRaw = o.opt("ok");
                    Object daemonRaw = o.opt("daemon");
                    validDaemon = Boolean.TRUE.equals(okRaw) && "tvd".equals(daemonRaw);
                    shellOps = o.opt("shellOps") instanceof Boolean b && b;
                    if (validDaemon) {
                        homeWatchdog = o.opt("homeWatchdog") instanceof Boolean hw && hw;
                        storageSave = o.opt("storageSave") instanceof Boolean ss && ss;
                        brightnessV1 = o.opt("brightnessV1") instanceof Boolean bv && bv;
                    }
                } catch (Exception ignored) {
                }
            }
            PingInfo info = new PingInfo(resp.code, resp.code == 200, ver, shellOps,
                    homeWatchdog, storageSave, brightnessV1, validDaemon);
            lastPing = info;
            lastProbeAtMs = now;
            return info;
        } catch (IOException | RuntimeException e) {
            PingInfo info = new PingInfo(0, false, "", false);
            lastPing = info;
            lastProbeAtMs = now;
            return info;
        }
    }

    void markDown() {
        lastPing = new PingInfo(0, false, "", false);
        lastProbeAtMs = 0L;
    }

    boolean isReachable() {
        return probe(false).reachable;
    }

    boolean hasShellOps() {
        return probe(false).shellOps;
    }

    String tvdVersion() {
        PingInfo p = lastPing;
        return p.reachable ? p.version : "";
    }

    Result settingsOp(String op, String ns, String key, String value) {
        try {
            JSONObject body = new JSONObject()
                    .put("op", op)
                    .put("ns", ns)
                    .put("key", key)
                    .put("value", value == null ? "" : value);
            return postJson("/internal/settings", body.toString());
        } catch (Exception e) {
            return Result.unhandled();
        }
    }

    Result forceStop(String pkg) {
        try {
            return postJson("/internal/force-stop", new JSONObject().put("pkg", pkg).toString());
        } catch (Exception e) {
            return Result.unhandled();
        }
    }

    Result trimCaches() {
        return postJson("/internal/trim-caches", "{}");
    }

    Result uninstall(String pkg) {
        try {
            return postJson("/internal/uninstall", new JSONObject().put("pkg", pkg).toString());
        } catch (Exception e) {
            return Result.unhandled();
        }
    }

    Result power(String action) {
        try {
            return postJson("/internal/power", new JSONObject().put("action", action).toString());
        } catch (Exception e) {
            return Result.unhandled();
        }
    }

    Result bluetooth(String action) {
        try {
            return postJson("/internal/bluetooth", new JSONObject().put("action", action).toString());
        } catch (Exception e) {
            return Result.unhandled();
        }
    }

    Result dumpsys(String target) {
        try {
            return postJson("/internal/dumpsys", new JSONObject().put("target", target).toString());
        } catch (Exception e) {
            return Result.unhandled();
        }
    }

    boolean hasBrightnessV1() {
        if (!hybridActive || secret.isEmpty()) return false;
        PingInfo p = probe(false);
        return p.reachable && p.validDaemon && p.brightnessV1;
    }

    /** Non-blocking capability read for main-thread reconciliation; never touches sockets. */
    boolean hasBrightnessV1Cached() {
        if (!hybridActive || secret.isEmpty()) return false;
        PingInfo p = lastPing;
        return p.reachable && p.validDaemon && p.brightnessV1;
    }

    /** Non-blocking cache-freshness check for scheduling asynchronous background refreshes. */
    boolean isProbeCacheFresh() {
        long last = lastProbeAtMs;
        return last > 0 && (System.currentTimeMillis() - last) < probeCacheMs;
    }

    Result setBrightness(int valueByte) {
        if (!hasBrightnessV1()) return Result.unhandled();
        int v = BrightnessPolicy.clampByte(valueByte);
        Result res = callBrightnessBounded("/internal/brightness", "{\"value\":" + v + "}");
        if (!res.ok || res.uncertain) return res;
        try {
            JSONObject o = new JSONObject(res.body);
            Object okRaw = o.opt("ok");
            Object valObj = o.opt("value");
            Object sysObj = o.opt("systemValue");
            Object modeObj = o.opt("mode");
            if (!Boolean.TRUE.equals(okRaw)
                    || !(valObj instanceof Integer || valObj instanceof Long)
                    || !(sysObj instanceof Integer || sysObj instanceof Long)
                    || !(modeObj instanceof Integer || modeObj instanceof Long)) {
                return Result.uncertain();
            }
            int rv = ((Number) valObj).intValue();
            int sys = ((Number) sysObj).intValue();
            int mode = ((Number) modeObj).intValue();
            if (rv != v || !BrightnessPolicy.isValidHardwareResponse(v, mode, sys)) {
                return Result.uncertain();
            }
            return res;
        } catch (Exception ignored) {
            return Result.uncertain();
        }
    }

    Result resetBrightness() {
        if (!hasBrightnessV1()) return Result.unhandled();
        Result res = callBrightnessBounded("/internal/brightness", "{\"reset\":true}");
        if (!res.ok || res.uncertain) return res;
        try {
            JSONObject o = new JSONObject(res.body);
            if (!Boolean.TRUE.equals(o.opt("ok")) || !Boolean.TRUE.equals(o.opt("released"))) {
                return Result.uncertain();
            }
            return res;
        } catch (Exception ignored) {
            return Result.uncertain();
        }
    }

    Result grantBrightnessOverlay() {
        if (!hasBrightnessV1()) return Result.unhandled();
        Result res = callBrightnessBounded("/internal/brightness/overlay", "{\"allow\":true}");
        if (!res.ok || res.uncertain) return res;
        try {
            JSONObject o = new JSONObject(res.body);
            if (!Boolean.TRUE.equals(o.opt("ok"))) return Result.uncertain();
            return res;
        } catch (Exception ignored) {
            return Result.uncertain();
        }
    }

    private Result callBrightnessBounded(String path, String jsonBody) {
        try {
            HttpResp resp = transport.call("POST", path, jsonBody, secret, port);
            if (resp.uncertain) {
                markDown();
                return Result.uncertain();
            }
            if (resp.code == 404) return Result.unhandled();
            boolean bodyUncertain = resp.code == 503 && isUncertainErrorBody(resp.body);
            return new Result(true, resp.code == 200, resp.code, resp.body, bodyUncertain);
        } catch (IOException e) {
            markDown();
            return Result.uncertain();
        }
    }

    static boolean isUncertainErrorBody(String body) {
        if (body == null || body.isEmpty()) return false;
        try {
            return "uncertain".equals(new JSONObject(body).optString("error", ""));
        } catch (Exception ignored) {
            return false;
        }
    }

    Result getWatchdog() {
        return watchdogCall("GET", null);
    }

    Result setWatchdog(boolean enabled) {
        return watchdogCall("POST", "{\"enabled\":" + (enabled ? "true" : "false") + "}");
    }

    private Result watchdogCall(String method, String jsonBody) {
        if (!hybridActive || secret.isEmpty()) return Result.unhandled();
        PingInfo p = probe(false);
        if (!p.reachable || !p.validDaemon || !p.homeWatchdog) {
            return Result.unhandled();
        }
        return callJsonBounded(method, "/internal/watchdog", jsonBody);
    }

    Result storageDestinations() {
        if (!hybridActive || secret.isEmpty()) return Result.unhandled();
        PingInfo p = probe(false);
        if (!p.reachable || !p.validDaemon || !p.storageSave) {
            return Result.unhandled();
        }
        return callJsonBounded("GET", "/internal/storage/destinations", null);
    }

    Result saveStorage(String destination, String basename, long size,
                       InputStream source, Consumer<Socket> tracker) {
        if (!hybridActive || secret.isEmpty()) return Result.unhandled();
        if (source == null || size < 0 || !LocalSendSave.isValidDestinationId(destination)
                || LocalSendSave.PRIVATE.equals(destination)) {
            return new Result(true, false, 400, "{\"ok\":false,\"error\":\"invalid_request\"}");
        }
        PingInfo p = probe(false);
        if (!p.reachable || !p.validDaemon || !p.storageSave) {
            return Result.unhandled();
        }
        String nameHex;
        try {
            byte[] utf8 = basename.getBytes(StandardCharsets.UTF_8);
            if (utf8.length == 0 || utf8.length > 200) {
                return new Result(true, false, 400, "{\"ok\":false,\"error\":\"invalid_request\"}");
            }
            nameHex = toHex(utf8);
        } catch (Exception e) {
            return new Result(true, false, 400, "{\"ok\":false,\"error\":\"invalid_request\"}");
        }
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("X-Tvd-Secret", secret);
        headers.put("X-Rox-Destination", destination);
        headers.put("X-Rox-Filename-Hex", nameHex);
        headers.put("Content-Type", "application/octet-stream");
        try {
            HttpResp resp = streamTransport.upload(
                    "/internal/storage/save", headers, size, source, port, tracker);
            if (resp.uncertain) {
                markDown();
                return Result.uncertain();
            }
            if (resp.code == 404) return Result.unhandled();
            return new Result(true, resp.code == 200, resp.code, resp.body);
        } catch (IOException e) {
            markDown();
            return Result.unhandled();
        }
    }

    private Result callJsonBounded(String method, String path, String jsonBody) {
        try {
            HttpResp resp = transport.call(method, path, jsonBody, secret, port);
            if (resp.code == 404) return Result.unhandled();
            return new Result(true, resp.code == 200, resp.code, resp.body);
        } catch (IOException e) {
            markDown();
            return Result.unhandled();
        }
    }

    private static String toHex(byte[] bytes) {
        char[] hex = "0123456789abcdef".toCharArray();
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = hex[v >>> 4];
            out[i * 2 + 1] = hex[v & 0x0F];
        }
        return new String(out);
    }

    private Result postJson(String path, String jsonBody) {
        PingInfo p = probe(false);
        if (!p.reachable || !p.shellOps) {
            return Result.unhandled();
        }
        return callJsonBounded("POST", path, jsonBody);
    }

    private static HttpResp socketCall(String method, String path, String jsonBody, String secret, int port)
            throws IOException {
        try (Socket s = new Socket(Proxy.NO_PROXY)) {
            s.connect(new InetSocketAddress("127.0.0.1", port), 400);
            s.setSoTimeout("/internal/dumpsys".equals(path) || "/internal/trim-caches".equals(path) ? 9000 : 4500);
            byte[] bodyBytes = jsonBody == null ? new byte[0] : jsonBody.getBytes(StandardCharsets.UTF_8);
            StringBuilder hdr = new StringBuilder();
            hdr.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
            hdr.append("Host: 127.0.0.1:").append(port).append("\r\n");
            hdr.append("X-Tvd-Secret: ").append(secret).append("\r\n");
            if (bodyBytes.length > 0) {
                hdr.append("Content-Type: application/json\r\n");
            }
            hdr.append("Content-Length: ").append(bodyBytes.length).append("\r\n");
            hdr.append("Connection: close\r\n\r\n");
            OutputStream os = s.getOutputStream();
            os.write(hdr.toString().getBytes(StandardCharsets.US_ASCII));
            if (bodyBytes.length > 0) os.write(bodyBytes);
            os.flush();

            return readBoundedHttpResp(s.getInputStream(),
                    (path.startsWith("/internal/watchdog") || path.startsWith("/internal/brightness"))
                            ? 4096 : 256 * 1024);
        }
    }

    private static HttpResp socketUpload(String path, Map<String, String> headers, long contentLength,
                                         InputStream body, int port, Consumer<Socket> tracker) throws IOException {
        Socket s = new Socket(Proxy.NO_PROXY);
        boolean sentAll = false;
        if (tracker != null) tracker.accept(s);
        try {
            s.connect(new InetSocketAddress("127.0.0.1", port), 400);
            s.setSoTimeout(10_000);
            StringBuilder hdr = new StringBuilder();
            hdr.append("POST ").append(path).append(" HTTP/1.1\r\n");
            hdr.append("Host: 127.0.0.1:").append(port).append("\r\n");
            for (Map.Entry<String, String> e : headers.entrySet()) {
                hdr.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            }
            hdr.append("Content-Length: ").append(contentLength).append("\r\n");
            hdr.append("Connection: close\r\n\r\n");
            OutputStream os = s.getOutputStream();
            os.write(hdr.toString().getBytes(StandardCharsets.US_ASCII));
            byte[] buf = new byte[64 * 1024];
            long remaining = contentLength;
            while (remaining > 0) {
                int want = (int) Math.min(buf.length, remaining);
                int n = body.read(buf, 0, want);
                if (n < 0) throw new IOException("source ended early");
                os.write(buf, 0, n);
                remaining -= n;
            }
            os.flush();
            s.shutdownOutput();
            sentAll = true;
            return readBoundedHttpResp(s.getInputStream(), 4096);
        } catch (IOException e) {
            if (sentAll) return new HttpResp(-1, "", true);
            throw e;
        } finally {
            try { s.close(); } catch (IOException ignored) {}
            if (tracker != null) tracker.accept(null);
        }
    }

    static HttpResp readBoundedHttpResp(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        int total = 0;
        while ((n = in.read(buf)) > 0) {
            total += n;
            if (total > maxBytes) throw new IOException("response too large");
            bo.write(buf, 0, n);
        }
        String raw = new String(bo.toByteArray(), StandardCharsets.UTF_8);
        int sep = raw.indexOf("\r\n\r\n");
        if (sep < 0) throw new IOException("malformed response");
        String head = raw.substring(0, sep);
        String respBody = raw.substring(sep + 4);
        int nl = head.indexOf("\r\n");
        String statusLine = nl < 0 ? head : head.substring(0, nl);
        String[] parts = statusLine.split(" ");
        if (parts.length < 2) throw new IOException("malformed status line");
        String statusToken = parts[1];
        if (statusToken.length() != 3
                || !isAsciiDigit(statusToken.charAt(0))
                || !isAsciiDigit(statusToken.charAt(1))
                || !isAsciiDigit(statusToken.charAt(2))) {
            throw new IOException("malformed status code");
        }
        int code = Integer.parseInt(statusToken);
        if (code < 100 || code > 599) throw new IOException("invalid status code");
        return new HttpResp(code, respBody);
    }

    private static boolean isAsciiDigit(char c) {
        return c >= '0' && c <= '9';
    }
}
