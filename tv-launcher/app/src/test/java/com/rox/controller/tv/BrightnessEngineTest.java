package com.rox.controller.tv;

import org.junit.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;

import static org.junit.Assert.*;

public class BrightnessEngineTest {
    private static final class FakePrefs implements BrightnessEngine.Prefs {
        int percent = 100;
        boolean hwPending, grantAttempted, everGranted;
        boolean failSave;
        int saves;

        @Override public int loadPercent() { return percent; }
        @Override public boolean loadHwPending() { return hwPending; }
        @Override public boolean loadGrantAttempted() { return grantAttempted; }
        @Override public boolean loadEverGranted() { return everGranted; }
        @Override public boolean save(int p, boolean hw, boolean att, boolean gr) {
            if (failSave) return false;
            saves++;
            percent = p;
            hwPending = hw;
            grantAttempted = att;
            everGranted = gr;
            return true;
        }
    }

    private static final class FakeWorker implements BrightnessEngine.Worker {
        final Queue<Runnable> tasks = new ArrayDeque<>();
        final List<Runnable> scheduled = new ArrayList<>();
        @Override public void execute(Runnable r) { tasks.add(r); }
        @Override public Object schedule(Runnable r, long delayMs) { scheduled.add(r); return r; }
        @Override public void cancel(Object handle) { scheduled.remove(handle); }
        void flushAll() {
            while (!tasks.isEmpty()) tasks.poll().run();
        }
        void fireScheduled() {
            List<Runnable> copy = new ArrayList<>(scheduled);
            scheduled.clear();
            for (Runnable r : copy) r.run();
            flushAll();
        }
    }

    private static final class FakeMain implements BrightnessEngine.MainExecutor {
        boolean timeoutNext;
        @Override public boolean isMain() { return true; }
        @Override public void post(Runnable r) { r.run(); }
        @Override public boolean runSync(Runnable r, long timeoutMs) {
            if (timeoutNext) return false;
            r.run();
            return true;
        }
    }

    private static final class FakeHw implements BrightnessEngine.HardwarePort {
        boolean capable;
        final List<String> calls = new ArrayList<>();
        TvdClient.Result nextSet = new TvdClient.Result(true, true, 200,
                "{\"ok\":true,\"value\":128,\"systemValue\":192,\"mode\":0}");
        TvdClient.Result nextReset = new TvdClient.Result(true, true, 200,
                "{\"ok\":true,\"released\":true}");
        TvdClient.Result nextGrant = new TvdClient.Result(true, true, 200, "{\"ok\":true}");

        @Override public boolean isCapable() { return capable; }
        @Override public TvdClient.Result setValue(int valueByte) {
            calls.add("set:" + valueByte);
            return nextSet;
        }
        @Override public TvdClient.Result reset() {
            calls.add("reset");
            return nextReset;
        }
        @Override public TvdClient.Result grantOverlay() {
            calls.add("grant");
            return nextGrant;
        }
    }

    private static final class FakeSink implements BrightnessEngine.SurfaceSink {
        boolean canOv, home = true;
        int overlayAlpha, launcherAlpha, clears;
        float maxObscure = 1f;

        @Override public boolean canOverlay() { return canOv; }
        @Override public float maxObscuringOpacity() { return maxObscure; }
        @Override public boolean hasHomeSink() { return home; }
        @Override public boolean applyOverlay(int a) {
            if (!canOv) return false;
            overlayAlpha = a;
            launcherAlpha = 0; // never stacked
            return true;
        }
        @Override public boolean applyLauncher(int a) {
            if (!home) return false;
            launcherAlpha = a;
            overlayAlpha = 0; // never stacked
            return true;
        }
        @Override public void clearAll() {
            overlayAlpha = 0;
            launcherAlpha = 0;
            clears++;
        }
    }

    private static final class Harness {
        long now = 1000L;
        final FakePrefs prefs = new FakePrefs();
        final FakeMain main = new FakeMain();
        final FakeWorker worker = new FakeWorker();
        final FakeHw hw = new FakeHw();
        final FakeSink sink = new FakeSink();
        final BrightnessEngine.Coordinator eng = new BrightnessEngine.Coordinator(
                () -> now, prefs, main, worker, hw, sink);
    }

    @Test public void launcherFallbackCapsAt191AndDeferredWhenNoHome() {
        Harness h = new Harness();
        h.eng.start();
        h.worker.flushAll();
        Object tok = new Object();
        h.eng.bindServer(tok, false);
        h.eng.setHomeVisible(true);

        BrightnessPolicy.Result r = h.eng.setPercent(0, false);
        assertTrue(r.isOk());
        assertEquals(BrightnessPolicy.Scope.LAUNCHER, r.snapshot.scope);
        assertEquals(BrightnessPolicy.Hardware.UNAVAILABLE, r.snapshot.hardware);
        assertEquals(191, r.snapshot.dimAlpha);
        assertEquals(191, h.sink.launcherAlpha);
        assertEquals(0, h.sink.overlayAlpha);

        // Foreign app in front -> deferred
        h.eng.setHomeVisible(false);
        assertEquals(BrightnessPolicy.Scope.DEFERRED, h.eng.snapshot().scope);
        assertEquals(0, h.sink.launcherAlpha);

        // Return home -> restored
        h.eng.setHomeVisible(true);
        assertEquals(BrightnessPolicy.Scope.LAUNCHER, h.eng.snapshot().scope);
        assertEquals(191, h.sink.launcherAlpha);
    }

    @Test public void hybridProfilePersistsMarkerBeforeHardwareWriteAndRespectsBlockers() {
        Harness h = new Harness();
        h.hw.capable = true;
        h.sink.canOv = true;
        h.eng.start();
        h.worker.flushAll();
        Object tok = new Object();
        h.eng.bindServer(tok, true);
        h.eng.setHomeVisible(true);

        // 50% -> v=128, h=192, hybrid alpha=63
        BrightnessPolicy.Result r = h.eng.setPercent(50, false);
        assertTrue(r.isOk());
        assertEquals(BrightnessPolicy.Scope.OVERLAY, r.snapshot.scope);
        assertEquals(63, r.snapshot.dimAlpha);
        assertEquals(63, h.sink.overlayAlpha);
        assertEquals(0, h.sink.launcherAlpha);
        assertEquals(0, h.hw.calls.size()); // coalesced 180ms

        // Blockers pause dim until ALL blockers leave
        h.eng.setBlocker(BrightnessEngine.Blocker.STATUS, true);
        assertEquals(BrightnessPolicy.Scope.DEFERRED, h.eng.snapshot().scope);
        assertEquals(0, h.sink.overlayAlpha);
        h.eng.setBlocker(BrightnessEngine.Blocker.PAIRING, true);
        h.eng.setBlocker(BrightnessEngine.Blocker.STATUS, false);
        assertEquals(0, h.sink.overlayAlpha);
        h.eng.setBlocker(BrightnessEngine.Blocker.PAIRING, false);
        assertEquals(63, h.sink.overlayAlpha);

        // Fire coalesced write -> persists pending marker BEFORE calling hardware
        h.worker.fireScheduled();
        assertTrue(h.prefs.hwPending);
        assertEquals(List.of("set:128"), h.hw.calls);
        assertEquals(BrightnessPolicy.Hardware.WRITTEN, h.eng.snapshot().hardware);
        assertEquals(Integer.valueOf(192), h.eng.snapshot().systemValue);

        // Fail save prevents first hardware write on fresh engine
        Harness h2 = new Harness();
        h2.hw.capable = true;
        h2.prefs.failSave = true;
        h2.eng.start();
        h2.worker.flushAll();
        h2.eng.bindServer(new Object(), true);
        h2.eng.setPercent(50, false);
        h2.worker.fireScheduled();
        assertTrue(h2.hw.calls.isEmpty());
        assertTrue(h2.eng.isStorageFailed());
    }

    @Test public void localResetSets5sPriorityAndOneShotOverlayGrant() {
        Harness h = new Harness();
        h.hw.capable = true;
        h.eng.start();
        h.worker.flushAll();
        h.eng.bindServer(new Object(), true);
        h.eng.setHomeVisible(true);

        // Eligible for one-shot grant at 100%
        assertTrue(h.eng.canOfferOverlayGrant());
        h.eng.requestOverlayGrant();
        h.worker.flushAll();
        assertEquals(List.of("grant"), h.hw.calls);
        assertFalse(h.eng.canOfferOverlayGrant()); // never re-prompts after attempt

        // Local dim then reset -> 5s priority blocks remote re-dim
        h.eng.setPercent(40, false);
        BrightnessPolicy.Result rst = h.eng.reset(false);
        assertTrue(rst.isOk());
        assertEquals(100, rst.snapshot.percent);
        BrightnessPolicy.Result blocked = h.eng.setPercent(20, true);
        assertEquals(409, blocked.httpCode);
        assertEquals("local_reset", blocked.error);

        // After 5s remote allowed again
        h.now += 5_000L;
        assertTrue(h.eng.setPercent(20, true).isOk());

        // Main-thread wait timeout returns 503 unavailable
        h.main.timeoutNext = true;
        assertEquals(503, h.eng.setPercent(30, true).httpCode);

        // Service destroy clears surface and invalidates server
        h.eng.onServiceDestroyed();
        assertEquals(0, h.sink.overlayAlpha);
        assertEquals(0, h.sink.launcherAlpha);
    }

    @Test public void lateInitDoesNotOverwriteFreshUserActionAndTrayUsesLocalPreview() {
        Harness h = new Harness();
        h.prefs.percent = 30;
        h.hw.capable = true;
        h.sink.canOv = true;
        h.eng.start(); // queued in worker, NOT flushed yet
        h.eng.bindServer(new Object(), true);
        h.eng.setHomeVisible(true);
        h.eng.setPercent(80, false);
        h.worker.flushAll(); // late init runs now
        assertEquals(80, h.eng.snapshot().percent);

        h.eng.setTrayOpen(true);
        assertEquals(BrightnessPolicy.Scope.LAUNCHER, h.eng.snapshot().scope);
        assertEquals(0, h.sink.overlayAlpha);
        assertTrue(h.sink.launcherAlpha > 0);
        h.eng.setTrayOpen(false);
        assertEquals(BrightnessPolicy.Scope.OVERLAY, h.eng.snapshot().scope);
    }
}
