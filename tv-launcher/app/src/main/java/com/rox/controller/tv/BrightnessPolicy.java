package com.rox.controller.tv;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;

/**
 * Pure-Java brightness contract, integer mapping, strict JSON parsing, and immutable snapshot model.
 * Guarantees at least 64/255 software transmission (dimAlpha <= 191) and hardware floor >= 128.
 */
final class BrightnessPolicy {
    static final int API_VERSION = 1;
    static final int MAX_DIM_ALPHA = 191;        // ~74.9% max dim; never round up to 192
    static final int HYBRID_MAX_DIM_ALPHA = 127; // paired with hardware >= 128
    static final int TRAY_SCRIM_ALPHA = 0x57;    // nominal SettingsTray backdrop dim
    static final int HARDWARE_MIN = 128;
    static final int HARDWARE_MAX = 255;
    static final int MAX_BODY_BYTES = 64;
    static final int MAX_DISPLAY_BODY_BYTES = 4096;

    enum Scope {
        OVERLAY("overlay"),
        LAUNCHER("launcher"),
        DEFERRED("deferred"),
        OFF("off");

        final String wire;
        Scope(String wire) { this.wire = wire; }
    }

    enum Hardware {
        IDLE("idle"),
        PENDING("pending"),
        WRITTEN("written"),
        UNAVAILABLE("unavailable"),
        DENIED("denied"),
        FAILED("failed"),
        UNCERTAIN("uncertain");

        final String wire;
        Hardware(String wire) { this.wire = wire; }
    }

    static final class Snapshot {
        final int percent;
        final int value;
        final int dimAlpha;
        final Scope scope;
        final Hardware hardware;
        final Integer systemValue;
        final long revision;
        final String epoch;

        Snapshot(int percent, Scope scope, Hardware hardware, Integer systemValue, long revision, int dimAlpha) {
            this(percent, scope, hardware, systemValue, revision, dimAlpha, null);
        }

        Snapshot(int percent, Scope scope, Hardware hardware, Integer systemValue,
                 long revision, int dimAlpha, String epoch) {
            int p = clampPercent(percent);
            this.percent = p;
            this.value = percentToByte(p);
            this.dimAlpha = p == 100 ? 0 : clampAlpha(dimAlpha);
            this.scope = scope == null ? Scope.OFF : scope;
            this.hardware = hardware == null ? Hardware.UNAVAILABLE : hardware;
            if (this.hardware == Hardware.WRITTEN && systemValue != null
                    && systemValue >= HARDWARE_MIN && systemValue <= HARDWARE_MAX) {
                this.systemValue = systemValue;
            } else {
                this.systemValue = null;
            }
            this.revision = Math.max(0L, revision);
            this.epoch = (epoch == null || epoch.isEmpty()) ? null : epoch;
        }

        static Snapshot clear(Hardware hardware, long revision) {
            return new Snapshot(100, Scope.OFF, hardware, null, revision, 0);
        }

        JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("ok", true);
                o.put("percent", percent);
                o.put("value", value);
                o.put("dimAlpha", dimAlpha);
                o.put("scope", scope.wire);
                o.put("hardware", hardware.wire);
                o.put("systemValue", systemValue == null ? JSONObject.NULL : systemValue);
                o.put("revision", revision);
                if (epoch != null) o.put("epoch", epoch);
            } catch (Exception ignored) {
            }
            return o;
        }
    }

    static final class Result {
        final int httpCode;
        final String error;
        final Snapshot snapshot;

        Result(int httpCode, String error, Snapshot snapshot) {
            this.httpCode = httpCode;
            this.error = error == null ? "" : error;
            this.snapshot = snapshot;
        }

        boolean isOk() {
            return httpCode == 200 && snapshot != null;
        }

        static Result ok(Snapshot snapshot) {
            return new Result(200, "", snapshot);
        }

        static Result err(int code, String error, Snapshot snapshot) {
            return new Result(code, error, snapshot);
        }
    }

    interface Port {
        Snapshot snapshot();
        Result setPercent(int percent, boolean fromRemote);
        Result reset(boolean fromRemote);
    }

    static final class Command {
        final boolean reset;
        final int percent;

        private Command(boolean reset, int percent) {
            this.reset = reset;
            this.percent = percent;
        }

        static Command set(int percent) {
            return new Command(false, clampPercent(percent));
        }

        static Command reset() {
            return new Command(true, 100);
        }
    }

    private BrightnessPolicy() {}

    static int clampPercent(int p) {
        return Math.max(0, Math.min(100, p));
    }

    static int clampByte(int v) {
        return Math.max(0, Math.min(255, v));
    }

    static int clampAlpha(int a) {
        return Math.max(0, Math.min(MAX_DIM_ALPHA, a));
    }

    static int clampAlpha(int a, int cap) {
        return Math.max(0, Math.min(Math.min(cap, MAX_DIM_ALPHA), a));
    }

    static int percentToByte(int p) {
        int cp = clampPercent(p);
        return (255 * cp + 50) / 100;
    }

    static int byteToPercent(int v) {
        int cv = clampByte(v);
        return (100 * cv + 127) / 255;
    }

    static int hardwareLevel(int valueByte) {
        int v = clampByte(valueByte);
        return HARDWARE_MIN + (v / 2);
    }

    static int hybridAlpha(int valueByte) {
        int h = hardwareLevel(valueByte);
        return clampAlpha(255 - h, HYBRID_MAX_DIM_ALPHA);
    }

    static int launcherAlpha(int percent) {
        int p = clampPercent(percent);
        return clampAlpha((MAX_DIM_ALPHA * (100 - p) + 50) / 100, MAX_DIM_ALPHA);
    }

    /** Overlay window alpha so Color.argb(191,0,0,0) * lp.alpha equals nominal a/255. */
    static float windowAlphaFor(int hybridDimAlpha) {
        return clampAlpha(hybridDimAlpha, HYBRID_MAX_DIM_ALPHA) / (float) MAX_DIM_ALPHA;
    }

    /**
     * Attenuates the tray scrim so scrim + active dimmer never exceeds 191/255 (~74.9%) effective
     * black opacity under either additive or SrcOver compositing.
     */
    static int trayScrimAlpha(int activeDimAlpha) {
        int d = clampAlpha(activeDimAlpha);
        return Math.max(0, Math.min(TRAY_SCRIM_ALPHA, MAX_DIM_ALPHA - d));
    }

    /** Exact SrcOver effective black alpha (0..255) for two stacked black layers. */
    static int combinedBlackAlpha(int bottomAlpha, int topAlpha) {
        int b = clampByte(bottomAlpha);
        int t = clampByte(topAlpha);
        return Math.min(255, t + (b * (255 - t) + 127) / 255);
    }

    /**
     * Respects Android 12+ maximum obscuring opacity for untrusted touches.
     * Android evaluates {@code lp.alpha = a / 191f} directly against {@code maxObscuringOpacity}.
     */
    static int capForObscuringOpacity(int desiredHybridAlpha, float maxObscuringOpacity) {
        int a = clampAlpha(desiredHybridAlpha, HYBRID_MAX_DIM_ALPHA);
        if (Float.isNaN(maxObscuringOpacity) || Float.isInfinite(maxObscuringOpacity) || maxObscuringOpacity >= 1f) {
            return a;
        }
        if (maxObscuringOpacity <= 0f) return 0;
        int limit = (int) Math.floor((double) maxObscuringOpacity * MAX_DIM_ALPHA);
        while (limit > 0 && limit / (float) MAX_DIM_ALPHA > maxObscuringOpacity) {
            limit--;
        }
        return clampAlpha(a, Math.min(limit, HYBRID_MAX_DIM_ALPHA));
    }

    static boolean isValidHardwareResponse(int sentByte, int mode, int systemValue) {
        return mode == 0 && systemValue == hardwareLevel(sentByte)
                && systemValue >= HARDWARE_MIN && systemValue <= HARDWARE_MAX;
    }

    // ---------------------------------------------------------------- strict parsers

    static Command parseBrightnessBody(byte[] body) {
        if (!isValidSmallUtf8(body, MAX_BODY_BYTES)) return null;
        int i = skipWs(body, 0);
        if (i >= body.length || body[i] != '{') return null;
        i = skipWs(body, i + 1);
        Command cmd;
        if (matchesLit(body, i, "\"percent\"")) {
            i = skipWs(body, i + 9);
            if (i >= body.length || body[i] != ':') return null;
            i = skipWs(body, i + 1);
            int[] parsed = parseUintStrict(body, i, 100);
            if (parsed == null) return null;
            cmd = Command.set(parsed[0]);
            i = parsed[1];
        } else if (matchesLit(body, i, "\"reset\"")) {
            i = skipWs(body, i + 7);
            if (i >= body.length || body[i] != ':') return null;
            i = skipWs(body, i + 1);
            if (!matchesLit(body, i, "true")) return null;
            cmd = Command.reset();
            i += 4;
        } else {
            return null;
        }
        i = skipWs(body, i);
        if (i >= body.length || body[i] != '}') return null;
        i = skipWs(body, i + 1);
        return i == body.length ? cmd : null;
    }

    /** Strictly parses legacy single-field {"brightness":N} (0..255) within the settings body limit. */
    static Integer parseDisplayBrightnessBody(byte[] body) {
        if (!isValidSmallUtf8(body, MAX_DISPLAY_BODY_BYTES)) return null;
        int i = skipWs(body, 0);
        if (i >= body.length || body[i] != '{') return null;
        i = skipWs(body, i + 1);
        if (!matchesLit(body, i, "\"brightness\"")) return null;
        i = skipWs(body, i + 12);
        if (i >= body.length || body[i] != ':') return null;
        i = skipWs(body, i + 1);
        int[] parsed = parseUintStrict(body, i, 255);
        if (parsed == null) return null;
        i = skipWs(body, parsed[1]);
        if (i >= body.length || body[i] != '}') return null;
        i = skipWs(body, i + 1);
        return i == body.length ? parsed[0] : null;
    }

    /**
     * Parses JSON payload to detect any top-level {@code "brightness"} key (including Unicode-escaped
     * or whitespace-reformatted variants), returning false for non-JSON or value-only mentions.
     */
    static boolean mentionsBrightnessKey(byte[] body) {
        if (body == null || body.length == 0) return false;
        try {
            String s = new String(body, StandardCharsets.UTF_8).trim();
            if (s.isEmpty()) return false;
            JSONObject obj = new JSONObject(s);
            return obj.has("brightness");
        } catch (Exception ignored) {
            return false;
        }
    }

    /** Parses legacy query decimal value strictly (0|[1-9][0-9]{0,2} in 0..255). */
    static Integer parseLegacyQueryByte(String raw) {
        if (raw == null || raw.isEmpty() || raw.length() > 3) return null;
        byte[] b = raw.getBytes(StandardCharsets.US_ASCII);
        if (b.length != raw.length()) return null;
        int[] parsed = parseUintStrict(b, 0, 255);
        if (parsed == null || parsed[1] != b.length) return null;
        return parsed[0];
    }

    static Integer parseStrictNumberObject(Object raw, int max) {
        if (!(raw instanceof Integer || raw instanceof Long)) return null;
        long v = ((Number) raw).longValue();
        if (v < 0 || v > max) return null;
        return (int) v;
    }

    private static boolean isValidSmallUtf8(byte[] body, int maxBytes) {
        if (body == null || body.length == 0 || body.length > maxBytes) return false;
        // Reject UTF-8 BOM
        if (body.length >= 3 && (body[0] & 0xFF) == 0xEF && (body[1] & 0xFF) == 0xBB && (body[2] & 0xFF) == 0xBF) {
            return false;
        }
        String text = new String(body, StandardCharsets.UTF_8);
        byte[] roundTrip = text.getBytes(StandardCharsets.UTF_8);
        if (roundTrip.length != body.length) return false;
        for (int i = 0; i < body.length; i++) {
            if (roundTrip[i] != body[i]) return false;
        }
        return true;
    }

    private static int skipWs(byte[] b, int i) {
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

    private static int[] parseUintStrict(byte[] b, int start, int max) {
        if (start >= b.length) return null;
        byte first = b[start];
        if (first < '0' || first > '9') return null;
        if (first == '0') {
            if (start + 1 < b.length && b[start + 1] >= '0' && b[start + 1] <= '9') return null;
            return new int[]{0, start + 1};
        }
        int acc = 0;
        int i = start;
        int digits = 0;
        while (i < b.length && b[i] >= '0' && b[i] <= '9') {
            digits++;
            if (digits > 3) return null;
            acc = acc * 10 + (b[i] - '0');
            i++;
        }
        if (acc > max) return null;
        return new int[]{acc, i};
    }
}
