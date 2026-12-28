package com.rox.controller;

import org.junit.Test;

import java.util.Locale;

import static org.junit.Assert.*;

/** Bound the text-bearing interior, not the decorative specular hairline outside the glyphs. */
public class GlassContrastTest {
    @Test public void materialLight() { verify(UiStyle.MATERIAL3, false, GlassFinish.LIQUID); }
    @Test public void materialDark() { verify(UiStyle.MATERIAL3, true, GlassFinish.LIQUID); }
    @Test public void frostedLight() { verify(UiStyle.IOS_GLASS, false, GlassFinish.FROSTED); }
    @Test public void frostedDark() { verify(UiStyle.IOS_GLASS, true, GlassFinish.FROSTED); }
    @Test public void liquidLight() { verify(UiStyle.IOS_GLASS, false, GlassFinish.LIQUID); }
    @Test public void liquidDark() { verify(UiStyle.IOS_GLASS, true, GlassFinish.LIQUID); }

    @Test public void alphaUsesStraightSourceOver() {
        assertEquals(0xFF808080, RoxTheme.over(0x80FFFFFF, 0xFF000000));
        assertEquals(0xC0AA0055, RoxTheme.over(0x80FF0000, 0x800000FF));
        assertEquals(0, RoxTheme.over(0, 0));
    }

    private static void verify(UiStyle style, boolean dark, GlassFinish finish) {
        RoxTheme c = new RoxTheme(style, dark, finish, (id, fallback) -> fallback);
        if (c.glass) {
            assertTrue((c.indicator >>> 24) > 0 && (c.indicator >>> 24) < 255);
            assertTrue((c.surfaceContainer >>> 24) < 255);
        }
        int worstIcon = 0, worstText = 0, worstLabel = 0;
        double icon = 22, body = 22, label = 22;
        int[] stops = {c.surface, c.backdropMid, c.backdropEnd};
        int[] samples = java.util.stream.IntStream.concat(java.util.Arrays.stream(stops),
                java.util.Arrays.stream(c.orbs)).toArray();
        for (int source : samples) {
            // The unfiltered fallback and the saturated liquid layer must both be legible.
            for (boolean enhanced : new boolean[]{false, true}) {
                boolean lens = enhanced && c.glass && finish == GlassFinish.LIQUID;
                int scene = lens ? saturate(source) : source;
                for (boolean highlight : new boolean[]{false, true}) {
                    int panel = c.glass ? c.surfaceContainer : c.surfaceLow;
                    int dock = RoxTheme.over(lens && highlight ? c.highlight(panel) : panel, scene);
                    int indicator = lens && highlight ? c.highlight(c.indicator) : c.indicator;
                    int pill = RoxTheme.over(indicator, lens ? saturate(dock) : dock);
                    if (RoxTheme.contrast(c.onIndicator, pill) < icon) {
                        worstIcon = pill;
                        icon = RoxTheme.contrast(c.onIndicator, pill);
                    }
                    if (RoxTheme.contrast(c.onSurface, dock) < label) {
                        worstLabel = dock;
                        label = RoxTheme.contrast(c.onSurface, dock);
                    }
                    for (int fill : new int[]{0, c.surfaceLow, c.surfaceContainer, c.surfaceHigh, c.surfaceHighest}) {
                        int bg = fill == 0 ? source : RoxTheme.over(lens && highlight ? c.highlight(fill) : fill, scene);
                        if (RoxTheme.contrast(c.onSurface, bg) < body) {
                            body = RoxTheme.contrast(c.onSurface, bg);
                            worstText = bg;
                        }
                        for (int ink : new int[]{c.onSurface, c.onSurfaceMuted, c.onSurfaceVariant, c.primary}) {
                            aa(ink, bg);
                        }
                    }
                }
            }
        }
        aa(c.onIndicator, worstIcon);
        aa(c.onSurface, worstLabel);
        aa(c.onPrimary, c.primary);
        aa(c.onPrimaryContainer, c.primaryContainer);
        // Split pill icon, readout, and muted button contrast checks
        for (int source : samples) {
            int pillBg = c.glass ? RoxTheme.over(c.surfaceContainer, source) : c.surfaceContainer;
            int iconBtnBg = RoxTheme.over(c.surfaceHigh, pillBg);
            assertTrue(RoxTheme.contrast(c.onSurface, iconBtnBg) >= 4.5);
            assertTrue(RoxTheme.contrast(c.onSurfaceVariant, pillBg) >= 4.5);
            assertTrue(RoxTheme.contrast(c.primary, pillBg) >= 3.0);
            int muteBg = RoxTheme.over(c.errorContainer, pillBg);
            assertTrue(RoxTheme.contrast(c.error, muteBg) >= 3.0);
        }
        System.out.printf(Locale.ROOT, "%s %s body %08X/%08X %.2f dock %08X/%08X %.2f label %08X/%08X %.2f%n",
                c.glass ? finish : style, dark ? "dark" : "light", c.onSurface, worstText, body,
                c.onIndicator, worstIcon, icon, c.onSurface, worstLabel, label);
    }

    private static int saturate(int rgb) {
        double y = 0.2126 * ((rgb >> 16) & 255) + 0.7152 * ((rgb >> 8) & 255) + 0.0722 * (rgb & 255);
        int result = 0xFF000000;
        for (int shift = 0; shift <= 16; shift += 8) {
            int component = (int) Math.round(y + 1.24 * (((rgb >> shift) & 255) - y));
            result |= Math.max(0, Math.min(component, 255)) << shift;
        }
        return result;
    }

    private static void aa(int ink, int bg) {
        double ratio = RoxTheme.contrast(ink, bg);
        assertTrue(String.format(Locale.ROOT, "%08X on %08X: %.3f", ink, bg, ratio), ratio >= 4.5);
    }
}
