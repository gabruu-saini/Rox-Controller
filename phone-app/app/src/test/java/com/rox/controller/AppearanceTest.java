package com.rox.controller;

import android.content.res.Configuration;

import org.junit.Test;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

import static org.junit.Assert.*;

public class AppearanceTest {
    @Test public void freshInstallAndUpgradeUseMaterialAndSystem() {
        Appearance a = Appearance.read(key -> null);
        assertEquals("material3", a.style.value);
        assertEquals("system", a.mode.value);
    }

    @Test public void corruptOrUnknownValuesAreNotAccepted() {
        for (Object bad : new Object[]{null, "", " ", "unknown", "DARK", "ios_glass ", 1, true}) {
            assertEquals(UiStyle.MATERIAL3, UiStyle.parse(bad));
            assertEquals(ThemeMode.SYSTEM, ThemeMode.parse(bad));
        }
        Appearance a = Appearance.read(key -> {
            if ("ui_style".equals(key)) throw new ClassCastException();
            return "dark";
        });
        assertEquals(UiStyle.MATERIAL3, a.style);
        assertEquals(ThemeMode.DARK, a.mode);
    }

    @Test public void preferencesRoundTripIndependently() {
        Map<String, String> store = new HashMap<>();
        for (UiStyle style : UiStyle.values()) {
            for (ThemeMode mode : ThemeMode.values()) {
                new Appearance(style, mode).write(store::put);
                assertEquals(style.value, store.get("ui_style"));
                assertEquals(mode.value, store.get("theme_mode"));
                Appearance loaded = Appearance.read(store::get);
                assertEquals(style, loaded.style);
                assertEquals(mode, loaded.mode);
            }
        }
    }

    @Test public void nightMaskIgnoresDeviceTypeAndHonorsOverrides() {
        int day = Configuration.UI_MODE_NIGHT_NO | Configuration.UI_MODE_TYPE_NORMAL;
        int night = Configuration.UI_MODE_NIGHT_YES | Configuration.UI_MODE_TYPE_CAR;
        assertTrue(ThemeMode.SYSTEM.isDark(night));
        assertFalse(ThemeMode.SYSTEM.isDark(day));
        assertFalse(ThemeMode.SYSTEM.isDark(Configuration.UI_MODE_NIGHT_UNDEFINED));
        assertTrue(ThemeMode.DARK.isDark(day));
        assertFalse(ThemeMode.LIGHT.isDark(night));
    }

    @Test public void contrastReferenceValues() {
        assertEquals(21.0, RoxTheme.contrast(0xFFFFFFFF, 0xFF000000), 0.0001);
        assertEquals(1.0, RoxTheme.contrast(0xFFFFFFFF, 0xFFFFFFFF), 0.0001);
        assertEquals(4.478, RoxTheme.contrast(0xFF777777, 0xFFFFFFFF), 0.001);
    }

    @Test public void materialLight() { checkPalette(UiStyle.MATERIAL3, false); }
    @Test public void materialDark() { checkPalette(UiStyle.MATERIAL3, true); }
    @Test public void glassLight() { checkPalette(UiStyle.IOS_GLASS, false); }
    @Test public void glassDark() { checkPalette(UiStyle.IOS_GLASS, true); }

    @Test public void lowContrastWallpaperTonesGetReadableForegrounds() {
        for (boolean dark : new boolean[]{true, false}) {
            for (int color : new int[]{0xFF000000, 0xFFFFFFFF, 0xFF777777, 0xFF223344}) {
                RoxTheme c = new RoxTheme(UiStyle.MATERIAL3, dark, (id, fallback) -> color);
                checkRoles(c);
            }
        }
    }

    private static void checkPalette(UiStyle style, boolean dark) {
        RoxTheme c = new RoxTheme(style, dark, (id, fallback) -> fallback);
        checkRoles(c);
        System.out.printf(Locale.ROOT, "%s %s: body %.2f, label %.2f, card %.2f, onPrimary %.2f, onContainer %.2f%n",
                style, dark ? "dark" : "light", aa(c.onSurface, c.surface),
                aa(c.onSurfaceVariant, c.surface), aa(c.onSurface, over(c.surfaceContainer, c.surface)),
                aa(c.onPrimary, c.primary), aa(c.onPrimaryContainer, c.primaryContainer));
    }

    private static void checkRoles(RoxTheme c) {
        for (int backdrop : new int[]{c.surface, c.backdropMid, c.backdropEnd}) {
            for (int fill : new int[]{backdrop, c.surfaceLow, c.surfaceContainer, c.surfaceHigh, c.surfaceHighest}) {
                int card = over(fill, backdrop);
                for (int fg : new int[]{c.onSurface, c.onSurfaceVariant, c.onSurfaceMuted, c.primary}) {
                    aa(fg, card);
                    if (c.glass && fill != backdrop) aa(fg, over(c.highlight(fill), backdrop));
                    aa(fg, over(c.surfaceHigh, card));
                }
            }
        }
        aa(c.onPrimary, c.primary);
        aa(c.onPrimaryContainer, c.primaryContainer);
        aa(c.onSecondaryContainer, c.secondaryContainer);
        aa(c.onTertiaryContainer, c.tertiaryContainer);
        aa(c.warningFg, c.warningBg);
        aa(c.error, c.errorContainer);
    }

    private static int over(int fill, int bg) {
        int alpha = fill >>> 24;
        int rgb = 0xFF000000;
        for (int shift = 0; shift <= 16; shift += 8) {
            int f = (fill >> shift) & 255, b = (bg >> shift) & 255;
            rgb |= ((f * alpha + b * (255 - alpha) + 127) / 255) << shift;
        }
        return rgb;
    }

    private static double aa(int fg, int bg) {
        double ratio = RoxTheme.contrast(fg, bg);
        assertTrue(String.format(Locale.ROOT, "%08x on %08x: %.3f", fg, bg, ratio), ratio >= 4.5);
        return ratio;
    }
}
