package com.rox.controller.tv;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

public class WallpaperSlotTest {
    @Test public void publishesCurrentRenderAndNeverRecyclesPublishedBitmap() {
        List<Object> recycled = new ArrayList<>();
        WallpaperSlot slot = new WallpaperSlot(recycled::add);
        Object owner = new Object();
        Object bmp1 = "bmp1";
        long g1 = slot.beginRender(owner, "k1");
        assertEquals(WallpaperSlot.State.RENDERING, slot.state());
        assertTrue(slot.acceptRender(g1, owner, bmp1, true, true, true));
        assertEquals(WallpaperSlot.State.PUBLISHED, slot.state());
        assertTrue(slot.hasPublished());
        assertTrue(recycled.isEmpty());

        boolean[] cleared = {false};
        slot.detach(() -> cleared[0] = true);
        assertTrue(cleared[0]);
        assertEquals(WallpaperSlot.State.DETACHED, slot.state());
        assertFalse(slot.hasPublished());
        assertNull(slot.published());
        // Published bitmap must NEVER be passed to disposer.
        assertTrue(recycled.isEmpty());
    }

    @Test public void discardsStaleOrInvalidUnpublishedBitmapsOnce() {
        List<Object> recycled = new ArrayList<>();
        WallpaperSlot slot = new WallpaperSlot(recycled::add);
        Object owner = new Object();
        long g1 = slot.beginRender(owner, "k1");
        long g2 = slot.beginRender(owner, "k2");

        // Stale g1 discarded once
        assertFalse(slot.acceptRender(g1, owner, "stale", true, true, true));
        assertEquals(List.of("stale"), recycled);

        // Dead owner discarded
        assertFalse(slot.acceptRender(g2, owner, "dead", false, true, true));
        assertEquals(List.of("stale", "dead"), recycled);

        // Null failed allocation resets cleanly without recycling
        assertFalse(slot.acceptRender(g2, owner, null, true, true, false));
        assertEquals(WallpaperSlot.State.EMPTY, slot.state());
        assertEquals(2, recycled.size());
    }

    @Test public void resumeReloadAndEpochGuardsCoverCustomWallpaperAndDuplicates() {
        assertTrue(WallpaperSlot.isEpochCurrent(3, 3));
        assertFalse(WallpaperSlot.isEpochCurrent(2, 3));

        // Single custom photo cleared by trim must reload on resume.
        assertTrue(WallpaperSlot.shouldReloadOnResume(true, true, false, false, false, false, false, false));
        // Already drawn custom photo does not reload.
        assertFalse(WallpaperSlot.shouldReloadOnResume(true, true, false, false, false, false, true, false));
        // Rox reloads when inactive/not hidden/not queued, skips duplicate when queued or in flight.
        assertTrue(WallpaperSlot.shouldReloadOnResume(true, true, true, false, false, false, false, false));
        assertFalse(WallpaperSlot.shouldReloadOnResume(true, true, true, false, false, true, false, false));
        assertFalse(WallpaperSlot.shouldReloadOnResume(true, true, true, true, false, false, false, false));
        assertFalse(WallpaperSlot.shouldReloadOnResume(true, true, true, false, true, false, false, false));
        // Already reloaded via pending photo id skips duplicate load.
        assertFalse(WallpaperSlot.shouldReloadOnResume(true, true, false, false, false, false, false, true));
    }
}
