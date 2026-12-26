package com.rox.controller.tv;

import android.content.res.Configuration;
import org.junit.Test;
import static org.junit.Assert.*;

public class TvThemeTest {
    @Test public void malformedSettingsUseLivingRoomDefaults() {
        TvTheme t = new TvTheme(null, "invalid", null, Configuration.UI_MODE_NIGHT_NO);
        assertTrue(t.dark);
        assertFalse(t.glass);
        assertTrue(new TvTheme("ios_glass", null, "invalid", 0).liquid);
    }

    @Test public void systemResolutionMasksTelevisionType() {
        int tv = Configuration.UI_MODE_TYPE_TELEVISION;
        assertFalse(new TvTheme("material3", "system", "", tv | Configuration.UI_MODE_NIGHT_NO).dark);
        assertTrue(new TvTheme("material3", "system", "", tv | Configuration.UI_MODE_NIGHT_YES).dark);
        assertTrue(new TvTheme("material3", "system", "", tv).dark);
    }

    @Test public void explicitChoiceWinsOverSystem() {
        assertTrue(new TvTheme("ios_glass", "dark", "liquid", Configuration.UI_MODE_NIGHT_NO).dark);
        assertFalse(new TvTheme("ios_glass", "light", "frosted", Configuration.UI_MODE_NIGHT_YES).dark);
    }

    @Test public void textFocusAndSelectionContrastAcrossAllSixThemes() {
        for (String mode : new String[]{"light", "dark"}) {
            for (String finish : new String[]{"material3", "frosted", "liquid"}) {
                boolean material = "material3".equals(finish);
                TvTheme theme = new TvTheme(material ? finish : "ios_glass", mode, finish, 0);
                assertEquals(!material, theme.glass);
                assertEquals("liquid".equals(finish), theme.liquid);
                contrast(theme.ink, theme.surface);
                contrast(theme.secondary, theme.surface);
                contrast(theme.focus, theme.surface);
                contrast(theme.onAccent, theme.accent);
                for (int photo : new int[]{0, 255}) {
                    contrast(theme.ink, composite(theme.scrim, photo));
                    contrast(theme.ink, composite(theme.tint, photo));
                    contrast(theme.secondary, composite(theme.tint, photo));
                }
            }
        }
    }

    private static int composite(int tint, int background) {
        int a = tint >>> 24, rgb = 0;
        for (int shift = 0; shift <= 16; shift += 8) {
            int value = (tint >> shift) & 255;
            rgb |= ((value * a + background * (255 - a) + 127) / 255) << shift;
        }
        return rgb;
    }

    private static double linear(int component) {
        double v = (component & 255) / 255d;
        return v <= .04045 ? v / 12.92 : Math.pow((v + .055) / 1.055, 2.4);
    }

    private static double luma(int c) {
        return .2126 * linear(c >> 16) + .7152 * linear(c >> 8) + .0722 * linear(c);
    }

    private static void contrast(int a, int b) {
        double x = luma(a), y = luma(b);
        double ratio = (Math.max(x, y) + .05) / (Math.min(x, y) + .05);
        assertTrue("contrast: " + ratio, ratio >= 4.5);
    }
}
