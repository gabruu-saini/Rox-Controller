package com.rox.controller.tv;

import org.junit.Test;

import static org.junit.Assert.*;

public class RoxStudioLayoutTest {
    @Test public void sixPalettesHaveDistinctBackdropsAndExpectedWordmarkColors() {
        RoxStudioLayout.Palette m3d = RoxStudioLayout.palette(false, false, true);
        RoxStudioLayout.Palette m3l = RoxStudioLayout.palette(false, false, false);
        RoxStudioLayout.Palette frd = RoxStudioLayout.palette(true, false, true);
        RoxStudioLayout.Palette frl = RoxStudioLayout.palette(true, false, false);
        RoxStudioLayout.Palette lqd = RoxStudioLayout.palette(true, true, true);
        RoxStudioLayout.Palette lql = RoxStudioLayout.palette(true, true, false);

        assertEquals(0xFF111421, m3d.sky);
        assertEquals(0xFFF5F0F1, m3l.sky);
        assertEquals(0xFF101D31, frd.sky);
        assertEquals(0xFFF0F6FF, frl.sky);
        assertEquals(0xFF080F21, lqd.sky);
        assertEquals(0xFFF6FAFF, lql.sky);
        assertFalse(m3d.frostedHighlight || m3d.liquidRims);
        assertTrue(frd.frostedHighlight && !frd.liquidRims);
        assertTrue(lqd.liquidRims && !lqd.frostedHighlight);
        assertEquals(0xFFF51B3E, m3d.wordmarkColors[1]);
        assertEquals(0xFFA2072D, m3l.wordmarkColors[1]);
        assertEquals(0.24f, m3d.washAlpha, 0.001f);
        assertEquals(0.18f, m3l.washAlpha, 0.001f);
        assertEquals(0.12f, m3d.redPoolAlpha, 0.001f);
        assertEquals(0.06f, m3l.redPoolAlpha, 0.001f);
    }

    @Test public void rasterSizeCapsAt1280x720AndHandlesOddOrInvalidSizes() {
        assertArrayEquals(new int[]{1280, 720}, RoxStudioLayout.rasterSize(1280, 720));
        assertArrayEquals(new int[]{1280, 720}, RoxStudioLayout.rasterSize(1920, 1080));
        assertArrayEquals(new int[]{1280, 720}, RoxStudioLayout.rasterSize(3840, 2160));
        assertArrayEquals(new int[]{1279, 720}, RoxStudioLayout.rasterSize(1921, 1081));
        assertArrayEquals(new int[]{640, 360}, RoxStudioLayout.rasterSize(640, 360));
        assertArrayEquals(new int[]{1, 1}, RoxStudioLayout.rasterSize(0, 720));
        assertArrayEquals(new int[]{1, 1}, RoxStudioLayout.rasterSize(-1, -1));
    }

    @Test public void safePlacementStaysBetweenHeaderAndDockAndHidesWhenCramped() {
        // 1920x1080, density 2, assumed headerBottom 300, bandTop 805, no history
        RoxStudioLayout.MarkBounds m = RoxStudioLayout.computeMark(1920, 1080, 96, 300, 805, 2f, false);
        assertTrue(m.visible);
        assertEquals(806f, m.width, 2f);
        assertEquals(260f, m.height, 2f);
        assertTrue(m.y >= 328f);
        assertTrue(m.y + m.height <= 681f);

        // History enabled shrinks bottom bound and keeps mark above worst-case lift
        RoxStudioLayout.MarkBounds mh = RoxStudioLayout.computeMark(1920, 1080, 96, 300, 805, 2f, true);
        assertTrue(mh.visible);
        assertTrue(mh.y + mh.height <= 681f - 164f);

        // Cramped space (< 40dp) hides mark
        RoxStudioLayout.MarkBounds cramped = RoxStudioLayout.computeMark(1280, 720, 64, 400, 500, 2f, true);
        assertFalse(cramped.visible);

        // RenderKey equality
        RoxStudioLayout.RenderKey k1 = new RoxStudioLayout.RenderKey(true, true, true, 1920, 1080, 300, 805, 96, false);
        RoxStudioLayout.RenderKey k2 = new RoxStudioLayout.RenderKey(true, true, true, 1920, 1080, 300, 805, 96, false);
        RoxStudioLayout.RenderKey k3 = new RoxStudioLayout.RenderKey(true, true, false, 1920, 1080, 300, 805, 96, false);
        assertEquals(k1, k2);
        assertEquals(k1.hashCode(), k2.hashCode());
        assertNotEquals(k1, k3);

        // Mapping to raster preserves center and aspect
        int[] r = RoxStudioLayout.rasterSize(1920, 1080);
        RoxStudioLayout.MarkBounds rm = RoxStudioLayout.mapToRaster(m, 1920, 1080, r[0], r[1]);
        assertTrue(rm.visible);
        assertEquals(m.width * 1280f / 1920f, rm.width, 1f);
        assertEquals(r[0] / 2f, rm.x + rm.width / 2f, 1f);
    }
}
