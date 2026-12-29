package com.rox.controller.tv;

import java.util.Objects;

/**
 * Pure-Java palette, safe-area layout, raster ceiling, and render-key math for Rox Studio (Adaptive).
 * Zero Android dependencies so it runs directly in JVM unit tests.
 */
final class RoxStudioLayout {
    static final int MAX_RASTER_W = 1280;
    static final int MAX_RASTER_H = 720;
    static final float MARK_UNIT_W = 320f;
    static final float MARK_UNIT_H = 100f;
    static final float MARK_TOTAL_H = 103f; // includes 3-unit wine shadow offset

    static final int[] DARK_WORDMARK_COLORS = {0xFFFF5665, 0xFFF51B3E, 0xFFC50832};
    static final int[] LIGHT_WORDMARK_COLORS = {0xFFBC1837, 0xFFA2072D, 0xFF760E29};
    static final float[] WORDMARK_STOPS = {0f, 0.48f, 1f};

    static final class Palette {
        final int sky, base, accentWash;
        final float washAlpha;
        final int[] wordmarkColors;
        final float redPoolAlpha;
        final boolean frostedHighlight;
        final boolean liquidRims;
        final boolean dark;

        Palette(int sky, int base, int accentWash, float washAlpha,
                int[] wordmarkColors, float redPoolAlpha,
                boolean frostedHighlight, boolean liquidRims, boolean dark) {
            this.sky = sky;
            this.base = base;
            this.accentWash = accentWash;
            this.washAlpha = washAlpha;
            this.wordmarkColors = wordmarkColors;
            this.redPoolAlpha = redPoolAlpha;
            this.frostedHighlight = frostedHighlight;
            this.liquidRims = liquidRims;
            this.dark = dark;
        }
    }

    static final class MarkBounds {
        final boolean visible;
        final float x, y, width, height, scale;

        MarkBounds(boolean visible, float x, float y, float width, float height, float scale) {
            this.visible = visible;
            this.x = x;
            this.y = y;
            this.width = width;
            this.height = height;
            this.scale = scale;
        }

        static MarkBounds hidden() {
            return new MarkBounds(false, 0f, 0f, 0f, 0f, 0f);
        }
    }

    static final class RenderKey {
        final boolean glass, liquid, dark;
        final int displayW, displayH, topPx, bottomPx, sidePx;
        final boolean showHistory;

        RenderKey(boolean glass, boolean liquid, boolean dark,
                  int displayW, int displayH, int topPx, int bottomPx, int sidePx, boolean showHistory) {
            this.glass = glass;
            this.liquid = glass && liquid;
            this.dark = dark;
            this.displayW = displayW;
            this.displayH = displayH;
            this.topPx = topPx;
            this.bottomPx = bottomPx;
            this.sidePx = sidePx;
            this.showHistory = showHistory;
        }

        @Override public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof RenderKey r)) return false;
            return glass == r.glass && liquid == r.liquid && dark == r.dark
                    && displayW == r.displayW && displayH == r.displayH
                    && topPx == r.topPx && bottomPx == r.bottomPx
                    && sidePx == r.sidePx && showHistory == r.showHistory;
        }

        @Override public int hashCode() {
            return Objects.hash(glass, liquid, dark, displayW, displayH, topPx, bottomPx, sidePx, showHistory);
        }
    }

    private RoxStudioLayout() {}

    static Palette palette(boolean glass, boolean liquid, boolean dark) {
        int[] wm = dark ? DARK_WORDMARK_COLORS : LIGHT_WORDMARK_COLORS;
        float wash = dark ? 0.24f : 0.18f;
        float pool = dark ? 0.12f : 0.06f;
        if (!glass) {
            return dark
                    ? new Palette(0xFF111421, 0xFF261523, 0xFF78304B, wash, wm, pool, false, false, true)
                    : new Palette(0xFFF5F0F1, 0xFFE7EAF3, 0xFFDFABBA, wash, wm, pool, false, false, false);
        }
        if (!liquid) {
            return dark
                    ? new Palette(0xFF101D31, 0xFF252239, 0xFF545B91, wash, wm, pool, true, false, true)
                    : new Palette(0xFFF0F6FF, 0xFFE1DFED, 0xFFAABFE1, wash, wm, pool, true, false, false);
        }
        return dark
                ? new Palette(0xFF080F21, 0xFF1E1230, 0xFF305A92, wash, wm, pool, false, true, true)
                : new Palette(0xFFF6FAFF, 0xFFDDEAF8, 0xFF89C9EB, wash, wm, pool, false, true, false);
    }

    /** Caps raster to 1280x720 (RGB_565 ceiling = 1,843,200 B = 1.7578 MiB). */
    static int[] rasterSize(int displayW, int displayH) {
        if (displayW <= 0 || displayH <= 0) return new int[]{1, 1};
        double k = Math.min(1.0, Math.min(MAX_RASTER_W / (double) displayW, MAX_RASTER_H / (double) displayH));
        int rw = Math.max(1, (int) Math.floor(displayW * k));
        int rh = Math.max(1, (int) Math.floor(displayH * k));
        return new int[]{rw, rh};
    }

    static int safeTopPx(int headerBottomPx, float density) {
        return headerBottomPx + Math.round(14f * density);
    }

    static int safeBottomPx(int bandTopPx, float density, boolean showHistory) {
        int lift = showHistory ? Math.round((72f + 10f) * density) : 0;
        return bandTopPx - Math.round(48f * density) - Math.round(14f * density) - lift;
    }

    static MarkBounds computeMark(int displayW, int displayH, int sidePx,
                                  int headerBottomPx, int bandTopPx,
                                  float density, boolean showHistory) {
        if (displayW <= 0 || displayH <= 0 || density <= 0f) return MarkBounds.hidden();
        int top = safeTopPx(headerBottomPx, density);
        int bottom = safeBottomPx(bandTopPx, density, showHistory);
        int safeH = bottom - top;
        int safeW = displayW - 2 * (sidePx + Math.round(12f * density));
        if (safeW <= 0 || safeH < Math.round(40f * density)) return MarkBounds.hidden();
        float s = Math.min(Math.min(0.42f * displayW / MARK_UNIT_W, safeW / MARK_UNIT_W),
                0.86f * safeH / MARK_TOTAL_H);
        if (s <= 0f || Float.isNaN(s) || Float.isInfinite(s)) return MarkBounds.hidden();
        float mw = MARK_UNIT_W * s;
        float mh = MARK_TOTAL_H * s;
        float x = (displayW - mw) / 2f;
        float y = (top + bottom - mh) / 2f;
        return new MarkBounds(true, x, y, mw, mh, s);
    }

    /** Maps display-space mark bounds into raster-space matching ImageView CENTER_CROP. */
    static MarkBounds mapToRaster(MarkBounds displayMark, int displayW, int displayH, int rasterW, int rasterH) {
        if (displayMark == null || !displayMark.visible
                || displayW <= 0 || displayH <= 0 || rasterW <= 0 || rasterH <= 0) {
            return MarkBounds.hidden();
        }
        float scale = Math.max(displayW / (float) rasterW, displayH / (float) rasterH);
        float dx = (displayW - rasterW * scale) / 2f;
        float dy = (displayH - rasterH * scale) / 2f;
        float rs = displayMark.scale / scale;
        return new MarkBounds(true,
                (displayMark.x - dx) / scale,
                (displayMark.y - dy) / scale,
                displayMark.width / scale,
                displayMark.height / scale,
                rs);
    }
}
