package com.rox.controller;

/** Three distinct impulses, with a return toward gravity between peaks. Times are monotonic. */
final class ShakeDetector {
    static final String PREFERENCE = "shake_to_report";
    interface Preferences {
        boolean getBoolean(String key, boolean fallback);
    }

    static boolean enabled(Preferences prefs) {
        return prefs.getBoolean(PREFERENCE, false);
    }

    private static final float G = 9.80665f;
    private static final long WINDOW_MS = 1200;
    private static final long COOLDOWN_MS = 10_000;

    private long first, last, cooldownUntil;
    private int peaks;
    private boolean high;

    boolean sample(long ms, float x, float y, float z) {
        if (ms < cooldownUntil) return false;
        float g2 = (x * x + y * y + z * z) / (G * G);
        if (g2 < 1.5f * 1.5f) high = false;
        if (high || g2 < 2.5f * 2.5f || !Float.isFinite(g2)) return false;
        high = true;
        if (peaks != 0 && ms - last < 100) return false;
        if (peaks == 0 || ms - first > WINDOW_MS) {
            first = ms;
            peaks = 0;
        }
        last = ms;
        if (++peaks < 3) return false;
        cooldownUntil = ms + COOLDOWN_MS;
        reset();
        return true;
    }

    void reset() {
        peaks = 0;
        high = false;
    }
}
