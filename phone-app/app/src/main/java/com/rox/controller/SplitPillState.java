package com.rox.controller;

/**
 * Pure-Java state machine and geometry calculator for the morphing Volume <-> Brightness split pill.
 * Zero Android dependencies for deterministic JVM unit testing.
 */
final class SplitPillState {
    static final int SIDE_VOLUME = 0;
    static final int SIDE_BRIGHTNESS = 1;
    static final int HEIGHT_DP = 56;
    static final int COLLAPSED_DP = 56;
    static final int GAP_DP = 8;
    static final int FULL_DURATION_MS = 240;
    static final float VOL_FADE_END = 0.24f;
    static final float BRIGHT_FADE_START = 0.76f;

    private float fraction; // 0 = Volume expanded, 1 = Brightness expanded
    private int target;     // SIDE_VOLUME or SIDE_BRIGHTNESS
    private long generation;
    private boolean dragging;
    private long suppressActionUntilMs;

    SplitPillState(int initialSide) {
        int s = initialSide == SIDE_BRIGHTNESS ? SIDE_BRIGHTNESS : SIDE_VOLUME;
        this.target = s;
        this.fraction = s;
    }

    float fraction() { return fraction; }
    int target() { return target; }
    long generation() { return generation; }
    boolean isDragging() { return dragging; }

    boolean isSettled() {
        return target == SIDE_VOLUME ? fraction <= 0.001f : fraction >= 0.999f;
    }

    void setDragging(boolean dragging) {
        this.dragging = dragging;
    }

    /** Requests a side switch. Returns true when a new animation/snap should begin. */
    boolean requestSide(int side, long nowMs, long doubleTapSuppressMs) {
        int s = side == SIDE_BRIGHTNESS ? SIDE_BRIGHTNESS : SIDE_VOLUME;
        if (dragging || target == s) return false;
        generation++;
        target = s;
        suppressActionUntilMs = nowMs + Math.max(0L, doubleTapSuppressMs);
        return true;
    }

    /** Returns true only for a deliberate settled press on the already-expanded icon. */
    boolean canTriggerActiveAction(int side, long nowMs) {
        int s = side == SIDE_BRIGHTNESS ? SIDE_BRIGHTNESS : SIDE_VOLUME;
        return !dragging && target == s && isSettled() && nowMs >= suppressActionUntilMs;
    }

    boolean applyFrame(long gen, float f) {
        if (gen != generation) return false;
        fraction = clamp01(f);
        return true;
    }

    boolean finish(long gen) {
        if (gen != generation) return false;
        fraction = target;
        return true;
    }

    boolean cancel(long gen) {
        return gen == generation;
    }

    void snap(int side) {
        int s = side == SIDE_BRIGHTNESS ? SIDE_BRIGHTNESS : SIDE_VOLUME;
        generation++;
        target = s;
        fraction = s;
        dragging = false;
    }

    /** Computes exact [leftWidthPx, rightWidthPx] into caller-provided array (zero frame allocation). */
    static void widthsPx(int totalW, int collapsedPx, int gapPx, float f, int[] out) {
        if (totalW <= 0) {
            out[0] = 0;
            out[1] = 0;
            return;
        }
        int expand = Math.max(0, totalW - gapPx - 2 * collapsedPx);
        int left = collapsedPx + Math.round(expand * (1f - clamp01(f)));
        out[0] = left;
        out[1] = Math.max(0, totalW - gapPx - left);
    }

    /** Computes exact [leftWidthPx, rightWidthPx] by subtraction so totals always match totalW - gap. */
    static int[] widthsPx(int totalW, int collapsedPx, int gapPx, float f) {
        int[] out = new int[2];
        widthsPx(totalW, collapsedPx, gapPx, f, out);
        return out;
    }

    /** Generates an opaque non-secret 128-bit identifier for saved Activity state matching. */
    static String newOpaquePeerId() {
        byte[] raw = new byte[16];
        new java.security.SecureRandom().nextBytes(raw);
        char[] hex = "0123456789abcdef".toCharArray();
        char[] out = new char[raw.length * 2];
        for (int i = 0; i < raw.length; i++) {
            int v = raw[i] & 0xFF;
            out[i * 2] = hex[v >>> 4];
            out[i * 2 + 1] = hex[v & 0x0F];
        }
        return new String(out);
    }

    /** Matches a non-secret saved peer ID against the current paired record; defaults to Volume. */
    static int restoreSide(String savedPeerId, String currentPeerId, int savedSide) {
        if (savedPeerId == null || savedPeerId.isEmpty() || !savedPeerId.equals(currentPeerId)) {
            return SIDE_VOLUME;
        }
        return savedSide == SIDE_BRIGHTNESS ? SIDE_BRIGHTNESS : SIDE_VOLUME;
    }

    static float volumeDetailAlpha(float f) {
        float c = clamp01(f);
        if (c >= VOL_FADE_END) return 0f;
        return 1f - (c / VOL_FADE_END);
    }

    static float brightnessDetailAlpha(float f) {
        float c = clamp01(f);
        if (c <= BRIGHT_FADE_START) return 0f;
        return (c - BRIGHT_FADE_START) / (1f - BRIGHT_FADE_START);
    }

    static int durationMs(float currentF, int targetSide) {
        float t = targetSide == SIDE_BRIGHTNESS ? 1f : 0f;
        return Math.round(FULL_DURATION_MS * Math.abs(t - clamp01(currentF)));
    }

    private static float clamp01(float v) {
        if (Float.isNaN(v)) return 0f;
        return Math.max(0f, Math.min(1f, v));
    }
}
