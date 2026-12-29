package com.rox.controller;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.*;

public class TvDisplayConfigTest {
    private static final Appearance GLASS =
            new Appearance(UiStyle.IOS_GLASS, ThemeMode.LIGHT, GlassFinish.FROSTED);

    private static JSONObject layout() throws Exception {
        JSONObject layout = new JSONObject()
                .put("columns", 5)
                .put("dock_packages", new JSONArray().put("example.app"))
                .put("wallpaper_seconds", 60)
                .put("use_wallpaper", false)
                .put("future_option", new JSONObject().put("active", true));
        TvDisplayConfig.addToPlan(layout, null, GLASS);
        return layout;
    }

    @Test public void neverReplaceLegacyOrMissingLayoutWithDefaults() throws Exception {
        assertNull(TvDisplayConfig.merge(null, TvDisplayConfig.appearance(GLASS)));
        JSONObject legacy = new JSONObject().put("columns", 6).put("wallpaper_seconds", 25);
        assertNull(TvDisplayConfig.merge(legacy, TvDisplayConfig.wallpaper(TvDisplayConfig.Mode.OWN)));
        JSONObject partial = layout();
        partial.remove("screensaver_timeout_sec");
        assertNull(TvDisplayConfig.merge(partial, TvDisplayConfig.timeout(TvDisplayConfig.Timeout.FIVE)));
    }

    @Test public void appearanceChangesPreserveUnrelatedTVOptionsAndSourceSnapshot() throws Exception {
        JSONObject source = layout().put("wallpaper_mode", "stock").put("screensaver_timeout_sec", 900);
        JSONObject updated = TvDisplayConfig.merge(source,
                TvDisplayConfig.appearance(new Appearance(UiStyle.MATERIAL3, ThemeMode.SYSTEM, GlassFinish.LIQUID)));
        assertEquals("material3", updated.getString("ui_style"));
        assertEquals("system", updated.getString("theme_mode"));
        assertEquals("liquid", updated.getString("glass_finish"));
        assertEquals("stock", updated.getString("wallpaper_mode"));
        assertEquals(900, updated.getInt("screensaver_timeout_sec"));
        assertEquals("example.app", updated.getJSONArray("dock_packages").getString(0));
        assertTrue(updated.getJSONObject("future_option").getBoolean("active"));
        assertEquals(5, updated.getInt("columns"));
        assertEquals(60, updated.getInt("wallpaper_seconds"));
        assertFalse(updated.getBoolean("use_wallpaper"));
        assertEquals("ios_glass", source.getString("ui_style"));
    }

    @Test public void independentControlsKeepTheLastSettingAndTheAppearance() throws Exception {
        JSONObject layout = layout();
        for (TvDisplayConfig.Mode mode : TvDisplayConfig.Mode.values()) {
            layout = TvDisplayConfig.merge(layout, TvDisplayConfig.wallpaper(mode));
            assertTrue(layout.getBoolean("use_wallpaper"));
            for (TvDisplayConfig.Timeout timer : TvDisplayConfig.Timeout.values()) {
                layout = TvDisplayConfig.merge(layout, TvDisplayConfig.timeout(timer));
                assertEquals(mode, TvDisplayConfig.Mode.parse(layout.get("wallpaper_mode")));
                assertEquals(timer, TvDisplayConfig.Timeout.parse(layout.get("screensaver_timeout_sec")));
                assertEquals("light", layout.getString("theme_mode"));
                assertEquals("frosted", layout.getString("glass_finish"));
            }
        }
    }

    @Test public void setupKeepsPreviousTVChoicesWithoutChangingPlanOrBackup() throws Exception {
        JSONObject plan = new JSONObject().put("columns", 4).put("use_wallpaper", false);
        JSONObject previous = layout().put("wallpaper_mode", "own").put("screensaver_timeout_sec", 300);
        TvDisplayConfig.addToPlan(plan, previous, GLASS);
        assertEquals(4, plan.getInt("columns"));
        assertFalse(plan.getBoolean("use_wallpaper"));
        assertEquals("own", plan.getString("wallpaper_mode"));
        assertEquals(300, plan.getInt("screensaver_timeout_sec"));
        assertEquals(5, previous.getInt("columns"));
    }

    @Test public void stagingAndCorruptSettingsUseSafeDefaults() throws Exception {
        JSONObject plan = layout();
        assertEquals("mixed", plan.getString("wallpaper_mode"));
        assertEquals(0, plan.getInt("screensaver_timeout_sec"));
        for (Object invalid : new Object[]{JSONObject.NULL, "", "120", "OWN", -120, 60, 120.5, 901,
                4294967416L, true}) {
            JSONObject corrupt = new JSONObject().put("wallpaper_mode", invalid)
                    .put("screensaver_timeout_sec", invalid);
            TvDisplayConfig.addToPlan(plan, corrupt, GLASS);
            assertEquals("mixed", plan.getString("wallpaper_mode"));
            assertEquals(0, plan.getInt("screensaver_timeout_sec"));
        }
    }

    @Test public void roxModeGatedByExplicitCapability() throws Exception {
        assertTrue(TvDisplayConfig.roxSupported(new JSONObject().put("roxStudio", true)));
        assertFalse(TvDisplayConfig.roxSupported(new JSONObject().put("roxStudio", "true")));
        assertFalse(TvDisplayConfig.roxSupported(new JSONObject()));
        assertEquals(4, TvDisplayConfig.supportedModes(true).length);
        assertEquals(3, TvDisplayConfig.supportedModes(false).length);

        JSONObject base = layout();
        assertNull(TvDisplayConfig.merge(base, TvDisplayConfig.wallpaper(TvDisplayConfig.Mode.ROX), false));
        JSONObject merged = TvDisplayConfig.merge(base, TvDisplayConfig.wallpaper(TvDisplayConfig.Mode.ROX), true);
        assertNotNull(merged);
        assertEquals("rox", merged.getString("wallpaper_mode"));
        assertTrue(merged.getBoolean("use_wallpaper"));
        assertEquals(5, merged.getInt("columns"));
        assertEquals(TvDisplayConfig.Mode.ROX, TvDisplayConfig.Mode.parse("rox"));
    }
}
