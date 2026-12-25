package com.rox.controller.tv;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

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

    static final class HttpResp {
        final int code;
        final String body;

        HttpResp(int code, String body) {
            this.code = code;
            this.body = body == null ? "" : body;
        }
    }

    static final class Result {
        final boolean handled;
        final boolean ok;
        final int code;
        final String body;

        Result(boolean handled, boolean ok, int code, String body) {
            this.handled = handled;
            this.ok = ok;
            this.code = code;
            this.body = body == null ? "" : body;
        }

        static Result unhandled() {
            return new Result(false, false, 0, "");
        }
    }

    static final class PingInfo {
        final int status;
        final boolean reachable;
        final String version;
        final boolean shellOps;

        PingInfo(int status, boolean reachable, String version, boolean shellOps) {
            this.status = status;
            this.reachable = reachable;
            this.version = version == null ? "" : version;
            this.shellOps = shellOps;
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
    private final long probeCacheMs;

    private volatile long lastProbeAtMs;
    private volatile PingInfo lastPing = new PingInfo(0, false, "", false);

    TvdClient(int port, String secret) {
        this(port, secret, TvdClient::socketCall, 10_000L);
    }

    TvdClient(int port, String secret, Transport transport, long probeCacheMs) {
        this.port = port;
        this.secret = secret == null ? "" : secret;
        this.transport = transport;
        this.probeCacheMs = probeCacheMs;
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
            if (resp.code == 200) {
                try {
                    JSONObject o = new JSONObject(resp.body);
                    ver = o.optString("version", "").trim();
                    shellOps = o.optBoolean("shellOps", false);
                } catch (Exception ignored) {
                }
            }
            PingInfo info = new PingInfo(resp.code, resp.code == 200, ver, shellOps);
            lastPing = info;
            lastProbeAtMs = now;
            return info;
        } catch (IOException e) {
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

    private Result postJson(String path, String jsonBody) {
        PingInfo p = probe(false);
        if (!p.reachable || !p.shellOps) {
            return Result.unhandled();
        }
        try {
            HttpResp resp = transport.call("POST", path, jsonBody, secret, port);
            if (resp.code == 404) {
                return Result.unhandled();
            }
            return new Result(true, resp.code == 200, resp.code, resp.body);
        } catch (IOException e) {
            markDown();
            return Result.unhandled();
        }
    }

    private static HttpResp socketCall(String method, String path, String jsonBody, String secret, int port)
            throws IOException {
        try (Socket s = new Socket()) {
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

            InputStream in = s.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            int total = 0;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > 256 * 1024) break;
                bo.write(buf, 0, n);
            }
            String raw = new String(bo.toByteArray(), StandardCharsets.UTF_8);
            int sep = raw.indexOf("\r\n\r\n");
            if (sep < 0) throw new IOException("malformed response");
            String head = raw.substring(0, sep);
            String body = raw.substring(sep + 4);
            int nl = head.indexOf("\r\n");
            String statusLine = nl < 0 ? head : head.substring(0, nl);
            String[] parts = statusLine.split(" ");
            int code = parts.length >= 2 ? Integer.parseInt(parts[1]) : 0;
            return new HttpResp(code, body);
        }
    }
}
