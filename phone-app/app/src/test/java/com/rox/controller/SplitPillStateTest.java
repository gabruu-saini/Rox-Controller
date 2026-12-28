package com.rox.controller;

import org.junit.Test;

import static org.junit.Assert.*;

public class SplitPillStateTest {
    @Test public void widthsAlwaysSumToTotalMinusGapAndMatch360dpAnchor() {
        int total = 328; // 360dp screen - 2*16dp margins
        int[] v = SplitPillState.widthsPx(total, 56, 8, 0f);
        assertEquals(264, v[0]);
        assertEquals(56, v[1]);
        assertEquals(total - 8, v[0] + v[1]);

        int[] b = SplitPillState.widthsPx(total, 56, 8, 1f);
        assertEquals(56, b[0]);
        assertEquals(264, b[1]);
        assertEquals(total - 8, b[0] + b[1]);

        for (int i = 0; i <= 100; i++) {
            float f = i / 100f;
            int[] w = SplitPillState.widthsPx(total, 56, 8, f);
            assertTrue(w[0] >= 56 && w[1] >= 56);
            assertEquals(total - 8, w[0] + w[1]);
        }
        assertArrayEquals(new int[]{0, 0}, SplitPillState.widthsPx(0, 56, 8, 0.5f));
    }

    @Test public void detailFadeWindowsNeverOverlap() {
        assertEquals(1f, SplitPillState.volumeDetailAlpha(0f), 0.001f);
        assertEquals(0f, SplitPillState.volumeDetailAlpha(0.24f), 0.001f);
        assertEquals(0f, SplitPillState.volumeDetailAlpha(0.5f), 0.001f);
        assertEquals(0f, SplitPillState.brightnessDetailAlpha(0.5f), 0.001f);
        assertEquals(0f, SplitPillState.brightnessDetailAlpha(0.76f), 0.001f);
        assertEquals(1f, SplitPillState.brightnessDetailAlpha(1f), 0.001f);
    }

    @Test public void reversalRapidTapDoubleTapSuppressionAndDragArbitration() {
        SplitPillState s = new SplitPillState(SplitPillState.SIDE_VOLUME);
        assertTrue(s.canTriggerActiveAction(SplitPillState.SIDE_VOLUME, 1000L));
        assertFalse(s.canTriggerActiveAction(SplitPillState.SIDE_BRIGHTNESS, 1000L));

        // Request switch to brightness
        assertTrue(s.requestSide(SplitPillState.SIDE_BRIGHTNESS, 1000L, 300L));
        long g1 = s.generation();
        // Repeat tap on target is no-op
        assertFalse(s.requestSide(SplitPillState.SIDE_BRIGHTNESS, 1020L, 300L));
        // Advance to midpoint
        assertTrue(s.applyFrame(g1, 0.5f));
        assertEquals(120, SplitPillState.durationMs(0.5f, SplitPillState.SIDE_VOLUME));

        // Midpoint reversal invalidates g1
        assertTrue(s.requestSide(SplitPillState.SIDE_VOLUME, 1120L, 300L));
        long g2 = s.generation();
        assertTrue(g2 > g1);
        assertFalse(s.applyFrame(g1, 0.9f));
        assertFalse(s.finish(g1));
        assertTrue(s.finish(g2));
        assertTrue(s.isSettled());
        // Double-tap suppression prevents accidental mute immediately after expansion
        assertFalse(s.canTriggerActiveAction(SplitPillState.SIDE_VOLUME, 1200L));
        assertTrue(s.canTriggerActiveAction(SplitPillState.SIDE_VOLUME, 1500L));

        // Drag blocks switching
        s.setDragging(true);
        assertFalse(s.requestSide(SplitPillState.SIDE_BRIGHTNESS, 2000L, 300L));
        s.setDragging(false);
        assertTrue(s.requestSide(SplitPillState.SIDE_BRIGHTNESS, 2000L, 300L));
        s.snap(SplitPillState.SIDE_BRIGHTNESS);
        assertEquals(1f, s.fraction(), 0.001f);
        assertTrue(s.isSettled());
    }

    @Test public void zeroAllocWidthsAndOpaquePeerRestore() {
        int[] out = new int[2];
        for (int i = 0; i <= 100; i++) {
            float f = i / 100f;
            int[] expected = SplitPillState.widthsPx(328, 56, 8, f);
            SplitPillState.widthsPx(328, 56, 8, f, out);
            assertArrayEquals(expected, out);
        }
        SplitPillState.widthsPx(0, 56, 8, 0.5f, out);
        assertArrayEquals(new int[]{0, 0}, out);

        String id1 = SplitPillState.newOpaquePeerId();
        String id2 = SplitPillState.newOpaquePeerId();
        assertTrue(id1.matches("[0-9a-f]{32}"));
        assertNotEquals(id1, id2);
        assertEquals(SplitPillState.SIDE_BRIGHTNESS,
                SplitPillState.restoreSide(id1, id1, SplitPillState.SIDE_BRIGHTNESS));
        assertEquals(SplitPillState.SIDE_VOLUME,
                SplitPillState.restoreSide(id1, id2, SplitPillState.SIDE_BRIGHTNESS));
        assertEquals(SplitPillState.SIDE_VOLUME,
                SplitPillState.restoreSide("", id1, SplitPillState.SIDE_BRIGHTNESS));
    }
}
