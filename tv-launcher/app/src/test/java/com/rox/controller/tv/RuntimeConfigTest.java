package com.rox.controller.tv;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class RuntimeConfigTest {

    private static RuntimeConfig.Config sampleDefaults() {
        return new RuntimeConfig.Config(
                1,
                "Alex",
                5,
                6,
                Arrays.asList("com.amazon.amazonvideo.livingroom", "in.startv.hotstar"),
                Arrays.asList("com.android.tv.settings", "com.mitv.dream"),
                false,
                true,
                30
        );
    }

    @Test
    public void defaultsFallbackWhenEmptyOrNull() {
        RuntimeConfig.Config def = sampleDefaults();
        assertEquals(def, RuntimeConfig.fromJson(null, def));
        assertEquals(def, RuntimeConfig.validateAndSanitize(new JSONObject(), def));
    }

    @Test
    public void legacyConfigHasLivingRoomSafeDefaults() throws Exception {
        RuntimeConfig.Config cfg = RuntimeConfig.fromJson(
                new JSONObject().put("greeting_name", "Kitchen").put("columns", 4), sampleDefaults());
        assertEquals("Kitchen", cfg.greetingName);
        assertEquals(4, cfg.columns);
        assertEquals("material3", cfg.uiStyle);
        assertEquals("dark", cfg.themeMode);
        assertEquals("liquid", cfg.glassFinish);
        assertEquals("mixed", cfg.wallpaperMode);
        assertEquals(0, cfg.screensaverTimeoutSec);
    }

    @Test
    public void invalidOrNullChoicesDoNotLeakThroughToUi() throws Exception {
        for (Object bad : new Object[]{JSONObject.NULL, "", "UNKNOWN", " LIGHT ", " iOS Glass",
                true, 42, new JSONArray(), new JSONObject()}) {
            JSONObject raw = new JSONObject().put("ui_style", bad).put("theme_mode", bad)
                    .put("glass_finish", bad).put("wallpaper_mode", bad)
                    .put("screensaver_timeout_sec", bad);
            assertEquals(sampleDefaults(), RuntimeConfig.fromJson(raw, sampleDefaults()));
        }
    }

    @Test
    public void timeoutRejectsCoercionRoundingAndOverflow() throws Exception {
        for (Object bad : new Object[]{-1, 1, 119.9, 120.1, 301, 901, 0x100000078L, "120", true}) {
            RuntimeConfig.Config cfg = RuntimeConfig.fromJson(
                    new JSONObject().put("screensaver_timeout_sec", bad), sampleDefaults());
            assertEquals(0, cfg.screensaverTimeoutSec);
        }
    }

    @Test
    public void optionalValuesRoundTripAndParticipateInEquality() throws Exception {
        JSONObject raw = new JSONObject().put("ui_style", "ios_glass").put("glass_finish", "frosted");
        for (String mode : new String[]{"system", "light", "dark"}) {
            for (String source : new String[]{"own", "mixed", "stock", "rox"}) {
                for (int timeout : new int[]{0, 120, 300, 600, 900}) {
                    raw.put("theme_mode", mode).put("wallpaper_mode", source)
                            .put("screensaver_timeout_sec", timeout);
                    RuntimeConfig.Config cfg = RuntimeConfig.fromJson(raw, sampleDefaults());
                    JSONObject encoded = RuntimeConfig.toJson(cfg);
                    assertEquals("ios_glass", encoded.getString("ui_style"));
                    assertEquals("frosted", encoded.getString("glass_finish"));
                    assertEquals(mode, encoded.getString("theme_mode"));
                    assertEquals(source, encoded.getString("wallpaper_mode"));
                    assertEquals(timeout, encoded.getInt("screensaver_timeout_sec"));
                    RuntimeConfig.Config decoded = RuntimeConfig.fromJson(encoded, sampleDefaults());
                    assertEquals(cfg, decoded);
                    assertEquals(cfg.hashCode(), decoded.hashCode());
                    assertFalse(sampleDefaults().equals(decoded));
                }
            }
        }
    }

    @Test
    public void trayEditsPreserveUnrelatedAppearanceAndLayoutFields() throws Exception {
        RuntimeConfig.Config before = RuntimeConfig.fromJson(new JSONObject()
                .put("ui_style", "ios_glass").put("theme_mode", "light")
                .put("glass_finish", "frosted").put("wallpaper_mode", "own")
                .put("wallpaper_seconds", 42).put("columns", 3), sampleDefaults());
        JSONObject merged = RuntimeConfig.merge(before, new JSONObject().put("screensaver_timeout_sec", 600));
        RuntimeConfig.Config after = RuntimeConfig.fromJson(merged, sampleDefaults());
        assertEquals(600, after.screensaverTimeoutSec);
        assertFalse(before.equals(after));
        assertEquals(0, before.screensaverTimeoutSec);
        assertEquals(before, RuntimeConfig.fromJson(merged.put("screensaver_timeout_sec", 0), sampleDefaults()));
    }

    @Test
    public void clampsOutOfRangeIntegers() throws Exception {
        RuntimeConfig.Config def = sampleDefaults();
        JSONObject low = new JSONObject()
                .put("version", 0)
                .put("columns", 1)
                .put("dock_columns", 2)
                .put("wallpaper_seconds", 1);
        RuntimeConfig.Config cLow = RuntimeConfig.fromJson(low, def);
        assertEquals(1, cLow.version);
        assertEquals(3, cLow.columns);
        assertEquals(4, cLow.dockColumns);
        assertEquals(10, cLow.wallpaperSeconds);

        JSONObject high = new JSONObject()
                .put("version", 2)
                .put("columns", 99)
                .put("dock_columns", 42)
                .put("wallpaper_seconds", 9999);
        RuntimeConfig.Config cHigh = RuntimeConfig.fromJson(high, def);
        assertEquals(2, cHigh.version);
        assertEquals(6, cHigh.columns);
        assertEquals(8, cHigh.dockColumns);
        assertEquals(300, cHigh.wallpaperSeconds);
    }

    @Test
    public void rejectsInvalidTypesAndPreservesDefaults() throws Exception {
        RuntimeConfig.Config def = sampleDefaults();
        JSONObject badTypes = new JSONObject()
                .put("version", "two")
                .put("greeting_name", 12345)
                .put("columns", "4")
                .put("dock_columns", true)
                .put("dock_packages", "com.example.app")
                .put("hidden_packages", new JSONObject())
                .put("show_recently_watched", "true")
                .put("use_wallpaper", 0)
                .put("wallpaper_seconds", JSONObject.NULL);
        assertEquals(def, RuntimeConfig.validateAndSanitize(badTypes, def));
    }

    @Test
    public void rejectsMaliciousPackagesAndDedupsPreservingOrder() throws Exception {
        RuntimeConfig.Config def = sampleDefaults();
        JSONArray dock = new JSONArray()
                .put("com.netflix.ninja")
                .put("com.netflix.ninja; rm -rf /")
                .put("../etc/passwd")
                .put("singlelabel")
                .put("1bad.pkg")
                .put("com..double")
                .put("com.google.android.youtube.tv")
                .put("com.netflix.ninja")
                .put("in.startv.hotstar")
                .put(JSONObject.NULL)
                .put(42);
        JSONArray maxDock = new JSONArray();
        for (int i = 0; i < 20; i++) maxDock.put("com.example.app" + i);
        JSONArray maxHidden = new JSONArray();
        for (int i = 0; i < 80; i++) maxHidden.put("org.hide.pkg" + i);

        RuntimeConfig.Config c1 = RuntimeConfig.fromJson(new JSONObject().put("dock_packages", dock), def);
        assertEquals(Arrays.asList(
                "com.netflix.ninja",
                "com.google.android.youtube.tv",
                "in.startv.hotstar"
        ), c1.dockPackages);

        RuntimeConfig.Config c2 = RuntimeConfig.fromJson(
                new JSONObject().put("dock_packages", maxDock).put("hidden_packages", maxHidden), def);
        assertEquals(12, c2.dockPackages.size());
        assertEquals("com.example.app0", c2.dockPackages.get(0));
        assertEquals("com.example.app11", c2.dockPackages.get(11));
        assertEquals(64, c2.hiddenPackages.size());
        assertEquals("org.hide.pkg0", c2.hiddenPackages.get(0));
        assertEquals("org.hide.pkg63", c2.hiddenPackages.get(63));
    }

    @Test
    public void sanitizesGreetingControlsAndTruncates() throws Exception {
        RuntimeConfig.Config def = sampleDefaults();
        JSONObject obj = new JSONObject()
                .put("greeting_name", "  \u0000Sam\r\n\tLee\u007F\u2028  ");
        assertEquals("SamLee", RuntimeConfig.fromJson(obj, def).greetingName);

        JSONObject empty = new JSONObject().put("greeting_name", " \n\r\t ");
        assertEquals("", RuntimeConfig.fromJson(empty, def).greetingName);

        JSONObject longName = new JSONObject()
                .put("greeting_name", "ABCDEFGHIJKLMNOPQRSTUVWXYZ1234567890");
        RuntimeConfig.Config cLong = RuntimeConfig.fromJson(longName, def);
        assertEquals(28, cLong.greetingName.length());
        assertEquals("ABCDEFGHIJKLMNOPQRSTUVWXYZ12", cLong.greetingName);
    }

    @Test
    public void roundTripsToJsonAndBack() throws Exception {
        RuntimeConfig.Config custom = new RuntimeConfig.Config(
                1,
                "Taylor",
                4,
                7,
                Arrays.asList("com.netflix.ninja", "com.spotify.tv.android"),
                Collections.singletonList("com.mitv.dream"),
                true,
                false,
                120
        );
        JSONObject json = RuntimeConfig.toJson(custom);
        RuntimeConfig.Config parsed = RuntimeConfig.fromJson(json, sampleDefaults());
        assertEquals(custom, parsed);
        assertTrue(json.getBoolean("show_recently_watched"));
        assertFalse(json.getBoolean("use_wallpaper"));
        assertEquals(120, json.getInt("wallpaper_seconds"));
    }

    @Test
    public void parseStrictObjectRejectsCorruptTruncatedAndOversized() throws Exception {
        assertNull(RuntimeConfig.parseStrictObject(null));
        assertNull(RuntimeConfig.parseStrictObject(""));
        assertNull(RuntimeConfig.parseStrictObject("   "));
        assertNull(RuntimeConfig.parseStrictObject("[1, 2, 3]"));
        assertNull(RuntimeConfig.parseStrictObject("{\"columns\": 4"));
        assertNull(RuntimeConfig.parseStrictObject("{\"columns\": 4} trailing"));
        assertNull(RuntimeConfig.parseStrictObject("{\"columns\": 4}{\"x\":1}"));
        assertNull(RuntimeConfig.parseStrictObject("not json"));

        StringBuilder huge = new StringBuilder("{\"greeting_name\":\"");
        for (int i = 0; i < RuntimeConfig.MAX_BYTES; i++) huge.append('a');
        huge.append("\"}");
        assertNull(RuntimeConfig.parseStrictObject(huge.toString()));

        JSONObject valid = RuntimeConfig.parseStrictObject("  {\"columns\": 4, \"use_wallpaper\": false}\n");
        assertNotNull(valid);
        assertEquals(4, valid.getInt("columns"));
    }

    @Test
    public void watchdogFlagStrictlyParsesSingleAsciiByteAndGenericJsonIgnoresIt() throws Exception {
        assertTrue(RuntimeConfig.parseWatchdogFlag(new byte[]{'1'}));
        assertFalse(RuntimeConfig.parseWatchdogFlag(new byte[]{'0'}));
        assertFalse(RuntimeConfig.parseWatchdogFlag(null));
        assertFalse(RuntimeConfig.parseWatchdogFlag(new byte[0]));
        assertFalse(RuntimeConfig.parseWatchdogFlag(new byte[]{'1', '\n'}));
        assertFalse(RuntimeConfig.parseWatchdogFlag(new byte[]{'1', '0'}));
        assertFalse(RuntimeConfig.parseWatchdogFlag(new byte[]{1}));
        assertFalse(RuntimeConfig.parseWatchdogFlag(new byte[]{'2'}));

        // Generic layout JSON must never carry or opt into home_watchdog.
        JSONObject withFlag = new JSONObject().put("columns", 4).put("home_watchdog", true);
        RuntimeConfig.Config cfg = RuntimeConfig.fromJson(withFlag, sampleDefaults());
        assertFalse(RuntimeConfig.toJson(cfg).has("home_watchdog"));
        JSONObject merged = RuntimeConfig.merge(sampleDefaults(), new JSONObject().put("columns", 3));
        assertFalse(merged.has("home_watchdog"));
    }
}
