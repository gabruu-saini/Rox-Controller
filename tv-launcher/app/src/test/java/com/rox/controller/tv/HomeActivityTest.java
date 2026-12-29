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
        assertFalse("HomeActivity must not read pending_photo_id outside Wallpapers lock",
                src.contains("prefs.getString(\"pending_photo_id\""));
        assertFalse("HomeActivity must not remove pending_photo_id outside Wallpapers lock",
                src.contains("remove(\"pending_photo_id\""));
        assertFalse("HomeActivity must not keep a separate PENDING_PHOTO_LOCK",
                src.contains("PENDING_PHOTO_LOCK"));
        assertTrue("HomeActivity must route consumes through Wallpapers.consumePendingPhotoIdIfEquals",
                src.contains("Wallpapers.consumePendingPhotoIdIfEquals(this, expectedPhotoId)"));
        assertTrue("HomeActivity must route reads through Wallpapers.peekPendingPhotoId",
                src.contains("Wallpapers.peekPendingPhotoId(this)"));

        String wpSrc = new String(Files.readAllBytes(
                Paths.get("src/main/java/com/rox/controller/tv/Wallpapers.java")),
                StandardCharsets.UTF_8);
        int showIdx = wpSrc.indexOf("static boolean show(");
        assertTrue(showIdx > 0);
        int lockIdx = wpSrc.indexOf("synchronized (PENDING_PHOTO_LOCK)", showIdx);
        int putIdx = wpSrc.indexOf("putString(\"pending_photo_id\"", showIdx);
        assertTrue("Wallpapers.show must guard pending_photo_id write with PENDING_PHOTO_LOCK",
                lockIdx > showIdx && putIdx > lockIdx);
    }

    @Test
    public void m8PendingPhotoLockSerializesWriterBetweenCompareAndRemove() throws Exception {
        String[] stored = {"1001"};
        java.util.concurrent.CountDownLatch inRemove = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch allowRemove = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch writerDone = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean consumerResult =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicReference<Throwable> error =
                new java.util.concurrent.atomic.AtomicReference<>();

        Wallpapers.PendingPhotoStore store = new Wallpapers.PendingPhotoStore() {
            @Override public String get() {
                return stored[0];
            }
            @Override public void remove() {
                // Pause strictly AFTER comparison matched "1001" and BEFORE clearing the key.
                inRemove.countDown();
                try {
                    if (!allowRemove.await(3, java.util.concurrent.TimeUnit.SECONDS)) {
                        throw new IllegalStateException("timed out waiting to finish remove");
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("interrupted in remove", ie);
                }
                stored[0] = null;
            }
        };

        Thread consumer = new Thread(() -> {
            try {
                consumerResult.set(Wallpapers.consumePendingPhotoIdIfEquals(store, "1001"));
            } catch (Throwable t) {
                error.compareAndSet(null, t);
            }
        }, "pending-photo-consumer");
        Thread writer = new Thread(() -> {
            try {
                synchronized (Wallpapers.PENDING_PHOTO_LOCK) {
                    stored[0] = "1002";
                }
                writerDone.countDown();
            } catch (Throwable t) {
                error.compareAndSet(null, t);
            }
        }, "pending-photo-writer");

        consumer.start();
        assertTrue("Consumer must reach remove barrier after compare",
                inRemove.await(3, java.util.concurrent.TimeUnit.SECONDS));

        writer.start();
        assertFalse("Writer must block on PENDING_PHOTO_LOCK while consumer is between compare and remove",
                writerDone.await(150, java.util.concurrent.TimeUnit.MILLISECONDS));

        allowRemove.countDown();
        consumer.join(3000);
        writer.join(3000);
        assertNull(error.get());
        assertFalse(consumer.isAlive());
        assertFalse(writer.isAlive());
        assertTrue(consumerResult.get());
        assertTrue("Writer must finish after consumer releases lock", writerDone.getCount() == 0);
        assertEquals("Newly written photo ID must not be lost", "1002", stored[0]);

        // Also verify writer winning before comparison prevents stale consume.
        synchronized (Wallpapers.PENDING_PHOTO_LOCK) {
            stored[0] = "1003";
        }
        Wallpapers.PendingPhotoStore plainStore = new Wallpapers.PendingPhotoStore() {
            @Override public String get() { return stored[0]; }
            @Override public void remove() { stored[0] = null; }
        };
        assertFalse(Wallpapers.consumePendingPhotoIdIfEquals(plainStore, "1002"));
        assertEquals("1003", stored[0]);
        assertTrue(Wallpapers.consumePendingPhotoIdIfEquals(plainStore, "1003"));
        assertNull(stored[0]);
    }
}
