package com.rox.controller.tv;

import org.json.JSONObject;
import org.junit.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.Assert.*;

public class BrightnessPolicyTest {
    @Test public void exhaustMappingVectorsCapsAndMonotonicity() {
        int prevV = -1, prevH = -1, prevHyb = 200, prevLaw = 200;
        for (int p = 0; p <= 100; p++) {
            int v = BrightnessPolicy.percentToByte(p);
            int h = BrightnessPolicy.hardwareLevel(v);
            int hyb = BrightnessPolicy.hybridAlpha(v);
            int law = BrightnessPolicy.launcherAlpha(p);
            assertTrue(v >= 0 && v <= 255 && v >= prevV);
            assertTrue(h >= 128 && h <= 255 && h >= prevH);
            assertTrue(hyb >= 0 && hyb <= 127 && hyb <= prevHyb);
            assertTrue(law >= 0 && law <= 191 && law <= prevLaw);
            assertTrue("never 192", law != 192 && hyb != 192);
            assertEquals(p, BrightnessPolicy.byteToPercent(v));
            // Product invariant for overlay window alpha * 191 fill == hyb
            float winAlpha = BrightnessPolicy.windowAlphaFor(hyb);
            assertEquals(hyb, Math.round(winAlpha * 191f));
            assertTrue(winAlpha >= 0f && winAlpha <= 1f);
            prevV = v;
            prevH = h;
            prevHyb = hyb;
            prevLaw = law;
        }
        // Exact spec table anchors
        int[][] table = {
                {0, 0, 128, 127, 191},
                {1, 3, 129, 126, 189},
                {25, 64, 160, 95, 143},
                {50, 128, 192, 63, 96},
                {75, 191, 223, 32, 48},
                {99, 252, 254, 1, 2},
                {100, 255, 255, 0, 0},
        };
        for (int[] row : table) {
            assertEquals(row[1], BrightnessPolicy.percentToByte(row[0]));
            assertEquals(row[2], BrightnessPolicy.hardwareLevel(row[1]));
            assertEquals(row[3], BrightnessPolicy.hybridAlpha(row[1]));
            assertEquals(row[4], BrightnessPolicy.launcherAlpha(row[0]));
        }
        assertEquals(0, BrightnessPolicy.clampAlpha(-50));
        assertEquals(191, BrightnessPolicy.clampAlpha(255));
        assertEquals(191, BrightnessPolicy.clampAlpha(Integer.MAX_VALUE));
        assertEquals(0, BrightnessPolicy.clampAlpha(Integer.MIN_VALUE));
        assertEquals(127, BrightnessPolicy.capForObscuringOpacity(127, 0.8f));
        assertEquals(95, BrightnessPolicy.capForObscuringOpacity(127, 0.5f));
        assertEquals(76, BrightnessPolicy.capForObscuringOpacity(127, 0.4f));
        assertEquals(0, BrightnessPolicy.capForObscuringOpacity(127, 0f));
        for (float maxOp : new float[]{0f, 0.1f, 0.25f, 0.4f, 0.5f, 0.66f, 0.8f, 1f}) {
            int capped = BrightnessPolicy.capForObscuringOpacity(127, maxOp);
            assertTrue("lp.alpha must be <= maxOpacity=" + maxOp,
                    BrightnessPolicy.windowAlphaFor(capped) <= maxOp);
        }
        // Combined tray scrim + active dimmer never exceeds 191/255.
        for (int dim = 0; dim <= BrightnessPolicy.MAX_DIM_ALPHA; dim++) {
            int scrim = BrightnessPolicy.trayScrimAlpha(dim);
            assertTrue(scrim >= 0 && scrim <= BrightnessPolicy.TRAY_SCRIM_ALPHA);
            assertTrue(dim + scrim <= BrightnessPolicy.MAX_DIM_ALPHA);
            assertTrue(BrightnessPolicy.combinedBlackAlpha(dim, scrim) <= BrightnessPolicy.MAX_DIM_ALPHA);
        }
    }

    @Test public void snapshotEnforcesSafetyCapAndSystemValueRule() throws Exception {
        BrightnessPolicy.Snapshot clamped = new BrightnessPolicy.Snapshot(
                0, BrightnessPolicy.Scope.LAUNCHER, BrightnessPolicy.Hardware.WRITTEN,
                50, 1, 255);
        assertEquals(191, clamped.dimAlpha);
        assertNull("systemValue below 128 must become null", clamped.systemValue);

        BrightnessPolicy.Snapshot clear = new BrightnessPolicy.Snapshot(
                100, BrightnessPolicy.Scope.OFF, BrightnessPolicy.Hardware.WRITTEN,
                255, 2, 99);
        assertEquals(0, clear.dimAlpha);
        assertEquals(Integer.valueOf(255), clear.systemValue);
        JSONObject j = clear.toJson();
        assertTrue(j.getBoolean("ok"));
        assertEquals(100, j.getInt("percent"));
        assertEquals(0, j.getInt("dimAlpha"));
        assertEquals("written", j.getString("hardware"));
    }

    @Test public void strictRequestParsersMatchRustCorpus() {
        BrightnessPolicy.Command c0 = BrightnessPolicy.parseBrightnessBody("{\"percent\":0}".getBytes(StandardCharsets.UTF_8));
        assertNotNull(c0);
        assertFalse(c0.reset);
        assertEquals(0, c0.percent);

        BrightnessPolicy.Command c100 = BrightnessPolicy.parseBrightnessBody(" { \"percent\" : 100 }\n".getBytes(StandardCharsets.UTF_8));
        assertNotNull(c100);
        assertEquals(100, c100.percent);

        BrightnessPolicy.Command rst = BrightnessPolicy.parseBrightnessBody("{\"reset\":true}".getBytes(StandardCharsets.UTF_8));
        assertNotNull(rst);
        assertTrue(rst.reset);

        for (String bad : new String[]{
                "", "{}", "{\"percent\":-1}", "{\"percent\":101}", "{\"percent\":01}",
                "{\"percent\":+5}", "{\"percent\":5.0}", "{\"percent\":1e1}",
                "{\"percent\":\"50\"}", "{\"percent\":true}", "{\"percent\":null}",
                "{\"percent\":10,\"percent\":20}", "{\"percent\":10,\"extra\":1}",
                "{\"percent\":1 0}", "{\"per\\u0063ent\":10}", "{\"percent\":99999999}",
                "{\"percent\":10} x", "\uFEFF{\"percent\":10}",
                "{\"reset\":false}", "{\"reset\":1}", "{\"reset\":true,\"percent\":50}"
        }) {
            assertNull("expected reject for " + bad,
                    BrightnessPolicy.parseBrightnessBody(bad.getBytes(StandardCharsets.UTF_8)));
        }
        assertNull(BrightnessPolicy.parseBrightnessBody("{\"percent\":10}                                                        ".getBytes(StandardCharsets.UTF_8)));

        assertEquals(Integer.valueOf(0), BrightnessPolicy.parseDisplayBrightnessBody("{\"brightness\":0}".getBytes(StandardCharsets.UTF_8)));
        assertEquals(Integer.valueOf(255), BrightnessPolicy.parseDisplayBrightnessBody("{\"brightness\":255}".getBytes(StandardCharsets.UTF_8)));
        assertNull(BrightnessPolicy.parseDisplayBrightnessBody("{\"brightness\":256}".getBytes(StandardCharsets.UTF_8)));
        assertNull(BrightnessPolicy.parseDisplayBrightnessBody("{\"brightness\":128,\"fontScale\":1.0}".getBytes(StandardCharsets.UTF_8)));
        assertNull(BrightnessPolicy.parseDisplayBrightnessBody("{\"brightness\":012}".getBytes(StandardCharsets.UTF_8)));

        assertEquals(Integer.valueOf(128), BrightnessPolicy.parseLegacyQueryByte("128"));
        assertNull(BrightnessPolicy.parseLegacyQueryByte("01"));
        assertNull(BrightnessPolicy.parseLegacyQueryByte("256"));
        assertNull(BrightnessPolicy.parseLegacyQueryByte("-1"));
        assertNull(BrightnessPolicy.parseLegacyQueryByte("12a"));

        // M10: JSON-parsed brightness key detection handles escaped/reformatted keys and ignores values.
        assertTrue(BrightnessPolicy.mentionsBrightnessKey("{\"brightness\":128}".getBytes(StandardCharsets.UTF_8)));
        assertTrue(BrightnessPolicy.mentionsBrightnessKey("{\"\\u0062rightness\":128}".getBytes(StandardCharsets.UTF_8)));
        assertTrue(BrightnessPolicy.mentionsBrightnessKey("{\n  \"br\\u0069ghtness\" : 128,\n  \"fontScale\": 1.0\n}".getBytes(StandardCharsets.UTF_8)));
        assertTrue(BrightnessPolicy.mentionsBrightnessKey("{\"\\u0062\\u0072\\u0069\\u0067htness\":10}".getBytes(StandardCharsets.UTF_8)));
        assertFalse(BrightnessPolicy.mentionsBrightnessKey("{\"fontScale\":1.0}".getBytes(StandardCharsets.UTF_8)));
        assertFalse(BrightnessPolicy.mentionsBrightnessKey("{\"note\":\"brightness\"}".getBytes(StandardCharsets.UTF_8)));
        assertFalse(BrightnessPolicy.mentionsBrightnessKey("not json".getBytes(StandardCharsets.UTF_8)));
    }
}
