package com.rox.controller.tv;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

import static org.junit.Assert.*;

public class HomeActivityTest {
    @Test
    public void m7ResumeReloadsWhenWallpaperChangeSkipsDecodeOnClearedDrawable() {
        // Passive update on stock/rox returns false -> shouldReloadOnResume inspects actual drawable.
        assertFalse(HomeActivity.WallpaperLifecycle.shouldDispatchWallpaperChange(false, "stock", 0, true));
        assertFalse(HomeActivity.WallpaperLifecycle.shouldDispatchWallpaperChange(false, "rox", 0, true));
        // Existing selected photo with added==null skips decoding inside onWallpapersChanged.
        assertFalse(HomeActivity.WallpaperLifecycle.shouldDispatchWallpaperChange(false, "mixed", 0, false));
        // Because decodeDispatched=false and drawable is cleared, resume MUST reload!
        assertTrue(WallpaperSlot.shouldReloadOnResume(true, true, false, false, false, false, false, false));
        // Explicit photo or newly missing index dispatches a decode.
        assertTrue(HomeActivity.WallpaperLifecycle.shouldDispatchWallpaperChange(true, "stock", 0, true));
        assertTrue(HomeActivity.WallpaperLifecycle.shouldDispatchWallpaperChange(false, "mixed", -1, false));
        assertTrue(HomeActivity.WallpaperLifecycle.shouldDispatchWallpaperChange(false, "mixed", 1, true));
    }

    @Test
    public void m8PendingPhotoConsumptionRequiresResumedActiveNonRecreatingWithViews() {
        assertTrue(HomeActivity.WallpaperLifecycle.canConsumePendingPhoto(true, false, false, true));
        assertFalse(HomeActivity.WallpaperLifecycle.canConsumePendingPhoto(false, false, false, true));
        assertFalse(HomeActivity.WallpaperLifecycle.canConsumePendingPhoto(true, true, false, true));
        assertFalse(HomeActivity.WallpaperLifecycle.canConsumePendingPhoto(true, false, true, true));
        assertFalse(HomeActivity.WallpaperLifecycle.canConsumePendingPhoto(true, false, false, false));
    }

    @Test
    public void roxDedupGuardsPreventInvalidatingActiveRequest() throws Exception {
        Object k1 = "key1";
        Object k2 = "key2";
        assertTrue(HomeActivity.WallpaperLifecycle.isDuplicateRoxPublished(true, WallpaperSlot.State.PUBLISHED, true, k1, k1));
        assertFalse(HomeActivity.WallpaperLifecycle.isDuplicateRoxPublished(true, WallpaperSlot.State.PUBLISHED, false, k1, k1));
        assertFalse(HomeActivity.WallpaperLifecycle.isDuplicateRoxPublished(false, WallpaperSlot.State.PUBLISHED, true, k1, k1));
        assertFalse(HomeActivity.WallpaperLifecycle.isDuplicateRoxPublished(true, WallpaperSlot.State.PUBLISHED, true, k1, k2));

        assertTrue(HomeActivity.WallpaperLifecycle.isDuplicateRoxInFlight(true, k1, k1));
        assertFalse(HomeActivity.WallpaperLifecycle.isDuplicateRoxInFlight(false, k1, k1));
        assertFalse(HomeActivity.WallpaperLifecycle.isDuplicateRoxInFlight(true, k1, k2));

        String src = new String(Files.readAllBytes(
                Paths.get("src/main/java/com/rox/controller/tv/HomeActivity.java")),
                StandardCharsets.UTF_8);
        int reqMethod = src.indexOf("private void requestWallpaper(boolean fade)");
        assertTrue(reqMethod > 0);
        int dupPublished = src.indexOf("isDuplicateRoxPublished(", reqMethod);
        int dupInFlight = src.indexOf("isDuplicateRoxInFlight(", reqMethod);
        int bumpReq = src.indexOf("++wallpaperRequest", reqMethod);
        assertTrue(dupPublished > reqMethod && dupInFlight > dupPublished && bumpReq > dupInFlight);
    }

    @Test
    public void m8ConsumePendingPhotoIdIfEqualsPreservesConcurrentReplacement() throws Exception {
        String[] stored = {"1001"};
        HomeActivity.WallpaperLifecycle.PendingPhotoStore store =
                new HomeActivity.WallpaperLifecycle.PendingPhotoStore() {
                    @Override public String get() { return stored[0]; }
                    @Override public void remove() { stored[0] = null; }
                };

        // Peek "1001", then a concurrent caller replaces pending_photo_id with "1002".
        String peeked = store.get();
        stored[0] = "1002";
        assertFalse(HomeActivity.WallpaperLifecycle.consumePendingPhotoIdIfEquals(store, peeked));
        assertEquals("1002", stored[0]);

        // Matching ID clears cleanly; null expected ID is a no-op.
        assertFalse(HomeActivity.WallpaperLifecycle.consumePendingPhotoIdIfEquals(store, null));
        assertEquals("1002", stored[0]);
        assertTrue(HomeActivity.WallpaperLifecycle.consumePendingPhotoIdIfEquals(store, "1002"));
        assertNull(stored[0]);

        String src = new String(Files.readAllBytes(
                Paths.get("src/main/java/com/rox/controller/tv/HomeActivity.java")),
                StandardCharsets.UTF_8);
        assertFalse("HomeActivity must not call unconditional Wallpapers.consumePendingPhotoId",
                src.contains("Wallpapers.consumePendingPhotoId("));
    }
}
