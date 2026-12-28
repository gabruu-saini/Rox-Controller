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
        boolean cachedCapable;
        boolean onMainThread;
        int mainThreadProbes;
        int workerProbes;
        final List<String> calls = new ArrayList<>();
        TvdClient.Result nextSet = new TvdClient.Result(true, true, 200,
                "{\"ok\":true,\"value\":128,\"systemValue\":192,\"mode\":0}");
        TvdClient.Result nextReset = new TvdClient.Result(true, true, 200,
                "{\"ok\":true,\"released\":true}");
        TvdClient.Result nextGrant = new TvdClient.Result(true, true, 200, "{\"ok\":true}");

        @Override public boolean isCapableCached() { return cachedCapable; }
        @Override public boolean probeCapable() {
            if (onMainThread) mainThreadProbes++;
            else workerProbes++;
            cachedCapable = capable;
            return capable;
        }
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
        h.worker.flushAll(); // async capability probe finishes on worker (never main thread)
        assertEquals(0, h.hw.mainThreadProbes);
        assertTrue(h.hw.workerProbes >= 1);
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
        h.worker.flushAll();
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
        h.worker.flushAll();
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

    @Test public void trayScrimStaysUnder191AndListenerReceivesDynamicUpdates() {
        Harness h = new Harness();
        h.hw.capable = true;
        h.sink.canOv = true;
        h.eng.start();
        h.worker.flushAll();
        h.eng.bindServer(new Object(), true);
        h.worker.flushAll();
        h.eng.setHomeVisible(true);
        h.eng.setTrayOpen(true);

        List<BrightnessPolicy.Snapshot> seen = new ArrayList<>();
        h.eng.addListener(seen::add);
        for (int p = 0; p <= 100; p += 5) {
            h.eng.setPercent(p, true);
            BrightnessPolicy.Snapshot s = seen.get(seen.size() - 1);
            int scrimAlpha = SettingsTray.scrimAlphaFor(s);
            int activeDim = (s.scope == BrightnessPolicy.Scope.OFF || s.scope == BrightnessPolicy.Scope.DEFERRED)
                    ? 0 : s.dimAlpha;
            assertTrue("additive cap violated at p=" + p, activeDim + scrimAlpha <= BrightnessPolicy.MAX_DIM_ALPHA);
            assertTrue("SrcOver cap violated at p=" + p,
                    BrightnessPolicy.combinedBlackAlpha(activeDim, scrimAlpha) <= BrightnessPolicy.MAX_DIM_ALPHA);
        }
        assertEquals(0x57, SettingsTray.scrimAlphaFor(
                BrightnessPolicy.Snapshot.clear(BrightnessPolicy.Hardware.IDLE, 1)));
    }

    @Test public void uiReconciliationNeverRunsBlockingProbeOnMainThread() {
        Harness h = new Harness();
        h.hw.capable = true;
        h.sink.canOv = true;
        h.hw.onMainThread = true;
        h.eng.start();
        // Run bind/reconcile/tray/set/reset WITHOUT flushing worker yet (simulating main thread).
        h.eng.bindServer(new Object(), true);
        h.eng.setHomeVisible(true);
        h.eng.setTrayOpen(true);
        h.eng.canOfferOverlayGrant();
        h.eng.setPercent(50, false);
        h.eng.reset(false);
        assertEquals("Main thread must never invoke probeCapable()", 0, h.hw.mainThreadProbes);
        // Now allow worker to execute queued probe off the main thread.
        h.hw.onMainThread = false;
        h.worker.flushAll();
        assertTrue(h.hw.workerProbes >= 1);
    }

    @Test public void okResetAt100WithVerifiedWrittenOwnershipRestoresHardwareAndArms5sExclusion() {
        Harness h = new Harness();
        h.hw.capable = true;
        h.sink.canOv = true;
        h.eng.start();
        h.worker.flushAll();
        h.eng.bindServer(new Object(), true);
        h.worker.flushAll();
        h.eng.setHomeVisible(true);

        // Write 50% -> WRITTEN
        h.eng.setPercent(50, false);
        h.worker.fireScheduled();
        assertEquals(BrightnessPolicy.Hardware.WRITTEN, h.eng.snapshot().hardware);

        // Slide back to 100% -> writes 255, stays WRITTEN (auto mode still owned by daemon)
        h.hw.nextSet = new TvdClient.Result(true, true, 200,
                "{\"ok\":true,\"value\":255,\"systemValue\":255,\"mode\":0}");
        h.eng.setPercent(100, false);
        h.worker.fireScheduled();
        assertEquals(100, h.eng.snapshot().percent);
        assertEquals(BrightnessPolicy.Hardware.WRITTEN, h.eng.snapshot().hardware);
        assertTrue(h.eng.hasHardwareOwnership());
        assertTrue(SettingsTray.needsBrightnessClear(h.eng.snapshot(), h.eng.hasHardwareOwnership()));

        // OK-reset from 100% must invoke hw.reset() and arm 5,000 ms local reset exclusion.
        h.hw.calls.clear();
        h.eng.reset(false);
        h.worker.flushAll();
        assertEquals(List.of("reset"), h.hw.calls);
        assertEquals(BrightnessPolicy.Hardware.IDLE, h.eng.snapshot().hardware);
        assertFalse(h.eng.hasHardwareOwnership());
        assertEquals(409, h.eng.setPercent(40, true).httpCode);
    }

    @Test public void daemon503UncertainPreservesOwnershipAndDoesNotCollapseToUnavailable() {
        Harness h = new Harness();
        h.hw.capable = true;
        h.sink.canOv = true;
        h.hw.nextSet = new TvdClient.Result(true, false, 503,
                "{\"ok\":false,\"error\":\"uncertain\"}", true);
        h.eng.start();
        h.worker.flushAll();
        h.eng.bindServer(new Object(), true);
        h.worker.flushAll();
        h.eng.setHomeVisible(true);

        h.eng.setPercent(50, false);
        h.worker.fireScheduled();
        assertEquals(BrightnessPolicy.Hardware.UNCERTAIN, h.eng.snapshot().hardware);
        assertTrue(h.eng.hasHardwareOwnership());

        // Subsequent non-uncertain 503 busy/unavailable while owned must keep UNCERTAIN.
        h.hw.nextSet = new TvdClient.Result(true, false, 503,
                "{\"ok\":false,\"error\":\"busy\"}", false);
        h.eng.setPercent(40, false);
        h.worker.fireScheduled();
        assertEquals(BrightnessPolicy.Hardware.UNCERTAIN, h.eng.snapshot().hardware);
        assertTrue(h.eng.hasHardwareOwnership());
    }

    @Test public void staleQueuedPrefSaveCannotOverwriteDurableHwPendingMarker() {
        Harness h = new Harness();
        h.hw.capable = true;
        h.sink.canOv = true;
        h.eng.start();
        h.worker.flushAll();
        h.eng.bindServer(new Object(), true);
        h.worker.flushAll();
        h.eng.setHomeVisible(true);

        // Simulate exact M2 race: worker has already saved diskHwPending=true, and before
        // hw.setValue returns to flip hwMayBeAdjusted=true on main, a new setPercent(40) queues
        // persistAsync(40, hwPending=false, ...).
        final BrightnessEngine.Coordinator[] eng2Ref = new BrightnessEngine.Coordinator[1];
        BrightnessEngine.HardwarePort racyHw = new BrightnessEngine.HardwarePort() {
            boolean cap;
            @Override public boolean isCapableCached() { return cap; }
            @Override public boolean probeCapable() { cap = true; return true; }
            @Override public TvdClient.Result setValue(int valueByte) {
                if (valueByte == 128 && eng2Ref[0] != null) {
                    eng2Ref[0].setPercent(40, false); // sees hwMayBeAdjusted==false, queues persistAsync(..., false)
                }
                return new TvdClient.Result(true, true, 200,
                        "{\"ok\":true,\"value\":" + valueByte + ",\"systemValue\":" + BrightnessPolicy.hardwareLevel(valueByte) + ",\"mode\":0}");
            }
            @Override public TvdClient.Result reset() {
                return new TvdClient.Result(true, true, 200, "{\"ok\":true,\"released\":true}");
            }
            @Override public TvdClient.Result grantOverlay() {
                return new TvdClient.Result(true, true, 200, "{\"ok\":true}");
            }
        };
        BrightnessEngine.Coordinator eng2 = new BrightnessEngine.Coordinator(
                () -> h.now, h.prefs, h.main, h.worker, racyHw, h.sink);
        eng2Ref[0] = eng2;
        h.prefs.hwPending = false;
        eng2.start();
        h.worker.flushAll();
        eng2.bindServer(new Object(), true);
        h.worker.flushAll();
        eng2.setHomeVisible(true);
        eng2.setPercent(50, false);
        h.worker.fireScheduled();
        h.worker.flushAll();
        assertTrue("Durable pending marker must never be clobbered by stale false", h.prefs.hwPending);
    }
}
