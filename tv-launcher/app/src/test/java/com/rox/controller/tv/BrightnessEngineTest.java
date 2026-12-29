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

    @Test public void h3ResetPreservedAcrossUnavailableCapabilityAndInFlightProbe() {
        // (a) Reset while capability is unavailable (persisted hwPending from prior session).
        Harness h = new Harness();
        h.prefs.hwPending = true;
        h.hw.capable = false;
        h.sink.canOv = true;
        h.eng.start();
        h.worker.flushAll();
        h.eng.bindServer(new Object(), true);
        h.worker.flushAll(); // initial probe returns false
        h.eng.setHomeVisible(true);
        assertEquals(BrightnessPolicy.Hardware.UNCERTAIN, h.eng.snapshot().hardware);

        BrightnessPolicy.Result rst = h.eng.reset(false);
        assertTrue(rst.isOk());
        assertTrue(h.eng.isPendingHwReset());
        assertEquals(BrightnessPolicy.Hardware.UNCERTAIN, h.eng.snapshot().hardware);
        assertTrue(h.hw.calls.isEmpty());
        // 5,000 ms local reset exclusion blocks conflicting remote SET while pending.
        assertEquals(409, h.eng.setPercent(30, true).httpCode);
        assertTrue(h.eng.isPendingHwReset());

        // Capability recovers after cache TTL -> next probe executes hw.reset() before any write.
        h.now += BrightnessEngine.HW_PROBE_CACHE_MS + 1L;
        h.hw.capable = true;
        h.eng.setTrayOpen(true);
        h.worker.flushAll();
        assertEquals(List.of("reset"), h.hw.calls);
        assertFalse(h.eng.isPendingHwReset());
        assertEquals(BrightnessPolicy.Hardware.IDLE, h.eng.snapshot().hardware);
        assertFalse(h.prefs.hwPending);

        // (b) Reset while capability probe is in flight.
        Harness h2 = new Harness();
        h2.prefs.hwPending = true;
        h2.hw.capable = true;
        h2.sink.canOv = true;
        h2.eng.start();
        h2.worker.flushAll();
        h2.eng.bindServer(new Object(), true); // probe queued in worker, NOT flushed yet!
        h2.eng.setHomeVisible(true);
        assertTrue(h2.eng.reset(false).isOk());
        assertTrue(h2.eng.isPendingHwReset());
        assertEquals(409, h2.eng.setPercent(40, true).httpCode);
        // Complete the in-flight probe -> hw.reset() runs automatically.
        h2.worker.flushAll();
        assertEquals(List.of("reset"), h2.hw.calls);
        assertFalse(h2.eng.isPendingHwReset());
        assertEquals(BrightnessPolicy.Hardware.IDLE, h2.eng.snapshot().hardware);
    }

    @Test public void h2ThrowingProbeClearsInFlightFlagSoLaterRefreshSucceeds() {
        Harness h = new Harness();
        boolean[] throwNext = {true};
        BrightnessEngine.HardwarePort flakyHw = new BrightnessEngine.HardwarePort() {
            boolean cap;
            @Override public boolean isCapableCached() { return cap; }
            @Override public boolean probeCapable() {
                if (throwNext[0]) {
                    throw new NumberFormatException("bad status");
                }
                cap = true;
                return true;
            }
            @Override public TvdClient.Result setValue(int v) { return TvdClient.Result.unhandled(); }
            @Override public TvdClient.Result reset() { return TvdClient.Result.unhandled(); }
            @Override public TvdClient.Result grantOverlay() { return TvdClient.Result.unhandled(); }
        };
        BrightnessEngine.Coordinator eng = new BrightnessEngine.Coordinator(
                () -> h.now, h.prefs, h.main, h.worker, flakyHw, h.sink);
        eng.start();
        h.worker.flushAll();
        eng.bindServer(new Object(), true);
        h.worker.flushAll(); // throws inside probeCapable; finally must clear hwProbeInFlight
        assertEquals(BrightnessPolicy.Hardware.UNAVAILABLE, eng.snapshot().hardware);

        throwNext[0] = false;
        h.now += BrightnessEngine.HW_PROBE_CACHE_MS + 1L;
        eng.setTrayOpen(true);
        h.worker.flushAll();
        assertEquals(BrightnessPolicy.Hardware.IDLE, eng.snapshot().hardware);
    }

    @Test public void m2DelayedCommitDoesNotBlockMainAndStaleSnapshotCannotRegressHwPending() throws Exception {
        java.util.concurrent.CountDownLatch inSave = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch releaseSave = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean firstHwSave = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicBoolean persistedHw = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicInteger savedPercent = new java.util.concurrent.atomic.AtomicInteger(100);
        BrightnessEngine.Prefs blockingPrefs = new BrightnessEngine.Prefs() {
            @Override public int loadPercent() { return savedPercent.get(); }
            @Override public boolean loadHwPending() { return persistedHw.get(); }
            @Override public boolean loadGrantAttempted() { return false; }
            @Override public boolean loadEverGranted() { return false; }
            @Override public boolean save(int p, boolean hw, boolean att, boolean gr) {
                if (hw && firstHwSave.compareAndSet(false, true)) {
                    inSave.countDown();
                    try {
                        releaseSave.await(3, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                }
                savedPercent.set(p);
                persistedHw.set(hw);
                return true;
            }
        };
        java.util.concurrent.ExecutorService bg = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            FakeMain main = new FakeMain();
            FakeHw hw = new FakeHw();
            hw.capable = true;
            FakeSink sink = new FakeSink();
            sink.canOv = true;
            List<Runnable> scheduled = new ArrayList<>();
            BrightnessEngine.Worker asyncWorker = new BrightnessEngine.Worker() {
                @Override public void execute(Runnable r) { bg.execute(r); }
                @Override public Object schedule(Runnable r, long delayMs) { scheduled.add(r); return r; }
                @Override public void cancel(Object handle) { scheduled.remove(handle); }
            };
            BrightnessEngine.Coordinator eng = new BrightnessEngine.Coordinator(
                    () -> 1000L, blockingPrefs, main, asyncWorker, hw, sink);
            eng.start();
            eng.bindServer(new Object(), true);
            eng.setHomeVisible(true);
            // Wait briefly for initial probe task to run on bg.
            long deadline = System.currentTimeMillis() + 2000L;
            while (!hw.cachedCapable && System.currentTimeMillis() < deadline) {
                Thread.sleep(5);
            }
            assertTrue(hw.cachedCapable);

            eng.setPercent(50, false);
            List<Runnable> copy = new ArrayList<>(scheduled);
            scheduled.clear();
            for (Runnable r : copy) r.run();

            assertTrue("needMark save must start", inSave.await(2, java.util.concurrent.TimeUnit.SECONDS));
            // While prefs.save(50, true) is blocked on disk, main-thread update must stay unblocked!
            long t0 = System.nanoTime();
            BrightnessPolicy.Result r40 = eng.setPercent(40, false);
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
            assertTrue(r40.isOk());
            assertTrue("Main thread must not block on delayed commit: " + elapsedMs + "ms", elapsedMs < 250L);

            releaseSave.countDown();
            bg.shutdown();
            assertTrue(bg.awaitTermination(3, java.util.concurrent.TimeUnit.SECONDS));
            assertTrue("Stale persistAsync(40, false) must never regress hwPending", persistedHw.get());
            assertEquals(40, savedPercent.get());
        } finally {
            releaseSave.countDown();
            bg.shutdownNow();
        }
    }

    @Test public void m3QueuedBindRunnableCannotBindAfterShutdown() {
        Queue<Runnable> mainQueue = new ArrayDeque<>();
        BrightnessEngine.MainExecutor queuedMain = new BrightnessEngine.MainExecutor() {
            @Override public boolean isMain() { return false; }
            @Override public void post(Runnable r) { mainQueue.add(r); }
            @Override public boolean runSync(Runnable r, long timeoutMs) { r.run(); return true; }
        };
        FakePrefs prefs = new FakePrefs();
        FakeWorker worker = new FakeWorker();
        FakeHw hw = new FakeHw();
        FakeSink sink = new FakeSink();
        BrightnessEngine.Coordinator eng = new BrightnessEngine.Coordinator(
                () -> 1000L, prefs, queuedMain, worker, hw, sink);
        PhoneServer.LifecycleGate gate = new PhoneServer.LifecycleGate();
        int startGen = gate.startGen();
        Object tok = new Object();

        // 1. Post bind runnable (off-main, queued for later execution).
        assertTrue(gate.runIfActive(startGen,
                () -> eng.bindServer(tok, true, apply -> gate.runIfActive(startGen, apply))));
        assertEquals(1, mainQueue.size());

        // 2. Run shutdown synchronously before the posted bind runnable executes.
        gate.stop(() -> eng.clearServer(tok));

        // 3. Execute posted bind runnable (and clear runnable).
        while (!mainQueue.isEmpty()) mainQueue.poll().run();

        // 4. serviceBound must remain false.
        assertFalse("Posted bind runnable must not set serviceBound=true after shutdown", eng.isServiceBound());

        // Also verify internal lifecycleGen guard blocks unguarded bindServer calls.
        BrightnessEngine.Coordinator eng2 = new BrightnessEngine.Coordinator(
                () -> 1000L, prefs, queuedMain, worker, hw, sink);
        eng2.bindServer(tok, true);
        eng2.clearServer(tok);
        while (!mainQueue.isEmpty()) mainQueue.poll().run();
        assertFalse("Unguarded posted bind runnable must not bind after clearServer", eng2.isServiceBound());
    }

    @Test public void h3ResetPreservedAcrossSetBelow100InsideAndAfterExclusion() {
        // (a) Capability unavailable: reset stays pending across SET < 100 both inside and after 5s exclusion.
        Harness h = new Harness();
        h.prefs.hwPending = true;
        h.hw.capable = false;
        h.sink.canOv = true;
        h.eng.start();
        h.worker.flushAll();
        h.eng.bindServer(new Object(), true);
        h.worker.flushAll();
        h.eng.setHomeVisible(true);
        assertEquals(BrightnessPolicy.Hardware.UNCERTAIN, h.eng.snapshot().hardware);

        assertTrue(h.eng.reset(false).isOk());
        assertTrue(h.eng.isPendingHwReset());
        // Inside 5,000 ms local reset exclusion: remote rejected, local SET < 100 accepted yet keeps pendingHwReset.
        assertEquals(409, h.eng.setPercent(30, true).httpCode);
        assertTrue(h.eng.isPendingHwReset());
        assertTrue(h.eng.setPercent(40, false).isOk());
        assertEquals(40, h.eng.snapshot().percent);
        assertTrue("Local SET < 100 inside exclusion must preserve pendingHwReset", h.eng.isPendingHwReset());
        assertTrue(h.hw.calls.isEmpty());

        // After 5,000 ms exclusion expires: remote SET < 100 accepted yet keeps pendingHwReset.
        h.now += BrightnessEngine.LOCAL_RESET_PRIORITY_MS;
        assertTrue(h.eng.setPercent(30, true).isOk());
        assertEquals(30, h.eng.snapshot().percent);
        assertTrue("SET < 100 after exclusion must preserve pendingHwReset", h.eng.isPendingHwReset());
        assertTrue(h.hw.calls.isEmpty());

        // Capability recovers -> hw.reset() runs FIRST before any normal write scheduling.
        h.now += BrightnessEngine.HW_PROBE_CACHE_MS + 1L;
        h.hw.capable = true;
        h.eng.setTrayOpen(true);
        h.worker.flushAll();
        assertEquals(List.of("reset"), h.hw.calls);
        assertFalse(h.eng.isPendingHwReset());
        assertEquals(BrightnessPolicy.Hardware.IDLE, h.eng.snapshot().hardware);
        assertFalse(h.prefs.hwPending);

        // (b) Capability probe refreshing (in flight): SET < 100 still preserves pendingHwReset.
        Harness h2 = new Harness();
        h2.prefs.hwPending = true;
        h2.hw.capable = true;
        h2.sink.canOv = true;
        h2.eng.start();
        h2.worker.flushAll();
        h2.eng.bindServer(new Object(), true); // probe still queued
        h2.eng.setHomeVisible(true);
        assertTrue(h2.eng.reset(false).isOk());
        assertTrue(h2.eng.isPendingHwReset());
        assertTrue(h2.eng.setPercent(50, false).isOk());
        assertTrue("SET < 100 while probe refreshes must preserve pendingHwReset", h2.eng.isPendingHwReset());
        h2.worker.flushAll();
        assertEquals(List.of("reset"), h2.hw.calls);
        assertFalse(h2.eng.isPendingHwReset());
        assertEquals(BrightnessPolicy.Hardware.IDLE, h2.eng.snapshot().hardware);
    }

    @Test public void m2ResetEstablishesHwWriteSeqBeforeDispatchAndProtectsNewerWrites() {
        List<Runnable> tasks = new ArrayList<>();
        List<Runnable> scheduled = new ArrayList<>();
        BrightnessEngine.Worker manualWorker = new BrightnessEngine.Worker() {
            @Override public void execute(Runnable r) { tasks.add(r); }
            @Override public Object schedule(Runnable r, long delayMs) { scheduled.add(r); return r; }
            @Override public void cancel(Object handle) { scheduled.remove(handle); }
        };
        FakePrefs prefs = new FakePrefs();
        prefs.hwPending = true;
        FakeMain main = new FakeMain();
        FakeHw hw = new FakeHw();
        hw.capable = true;
        FakeSink sink = new FakeSink();
        sink.canOv = true;
        BrightnessEngine.Coordinator eng = new BrightnessEngine.Coordinator(
                () -> 1000L, prefs, main, manualWorker, hw, sink);
        eng.start();
        while (!tasks.isEmpty()) tasks.remove(0).run();
        eng.bindServer(new Object(), true);
        while (!tasks.isEmpty()) tasks.remove(0).run();
        eng.setHomeVisible(true);

        // (a) Interleaved persistence: run hw.reset() task BEFORE reset's persistAsync(100, true) task.
        assertTrue(eng.reset(false).isOk());
        assertEquals(2, tasks.size()); // [0]=persistAsync(100, true), [1]=hw.reset()
        Runnable persistResetTask = tasks.remove(0);
        Runnable hwResetTask = tasks.remove(0);
        hwResetTask.run(); // succeeds and queues persistClearHwAsync(resetSeq)
        assertEquals(1, tasks.size());
        Runnable clearMarkerTask = tasks.remove(0);
        persistResetTask.run();
        clearMarkerTask.run();
        assertFalse("Reset worker must clear durable hwPending even under interleaved persistence", prefs.hwPending);

        // (b) Interleaved reverse order: clearMarkerTask runs BEFORE delayed persistResetTask.
        eng.setPercent(50, false);
        while (!tasks.isEmpty()) tasks.remove(0).run();
        List<Runnable> copy = new ArrayList<>(scheduled);
        scheduled.clear();
        for (Runnable r : copy) r.run();
        while (!tasks.isEmpty()) tasks.remove(0).run();
        assertTrue(prefs.hwPending);

        assertTrue(eng.reset(false).isOk());
        Runnable persistResetTask2 = tasks.remove(0);
        Runnable hwResetTask2 = tasks.remove(0);
        hwResetTask2.run();
        Runnable clearMarkerTask2 = tasks.remove(0);
        clearMarkerTask2.run();
        persistResetTask2.run();
        assertFalse("Delayed reset persistence must not re-enable hwPending after clear", prefs.hwPending);

        // (c) Newer write after reset completes (before clearMarkerTask runs) bumps hwWriteSeq so clear is refused.
        eng.setPercent(50, false);
        while (!tasks.isEmpty()) tasks.remove(0).run();
        copy = new ArrayList<>(scheduled);
        scheduled.clear();
        for (Runnable r : copy) r.run();
        while (!tasks.isEmpty()) tasks.remove(0).run();
        assertTrue(prefs.hwPending);

        assertTrue(eng.reset(false).isOk());
        Runnable persistResetTask3 = tasks.remove(0);
        Runnable hwResetTask3 = tasks.remove(0);
        persistResetTask3.run();
        hwResetTask3.run(); // queues stale clearMarkerTask3 while hwMayBeAdjusted just became false
        Runnable staleClearTask = tasks.remove(0);

        eng.setPercent(40, false);
        while (!tasks.isEmpty()) tasks.remove(0).run();
        copy = new ArrayList<>(scheduled);
        scheduled.clear();
        for (Runnable r : copy) r.run(); // queues newer write worker (needMark bumps hwWriteSeq)
        while (!tasks.isEmpty()) tasks.remove(0).run();
        assertTrue(prefs.hwPending);

        staleClearTask.run();
        assertTrue("Stale reset clear must refuse to clear marker after newer write incremented hwWriteSeq",
                prefs.hwPending);
    }

    @Test public void h2ProductionExecutorWrapperPropagatesRejectionAndClearsProbeInFlight() {
        boolean[] reject = {true};
        List<String> logs = new ArrayList<>();
        java.util.concurrent.ScheduledThreadPoolExecutor exec =
                new java.util.concurrent.ScheduledThreadPoolExecutor(1) {
                    @Override public void execute(Runnable command) {
                        if (reject[0]) {
                            throw new java.util.concurrent.RejectedExecutionException("queue full secret=abc");
                        }
                        command.run();
                    }
                    @Override public java.util.concurrent.ScheduledFuture<?> schedule(
                            Runnable command, long delay, java.util.concurrent.TimeUnit unit) {
                        if (reject[0]) {
                            throw new java.util.concurrent.RejectedExecutionException("queue full secret=abc");
                        }
                        return super.schedule(command, delay, unit);
                    }
                };
        try {
            BrightnessEngine.Worker prodWorker = BrightnessEngine.createExecutorWorker(exec, logs::add);
            FakePrefs prefs = new FakePrefs();
            FakeMain main = new FakeMain();
            FakeHw hw = new FakeHw();
            hw.capable = true;
            FakeSink sink = new FakeSink();
            BrightnessEngine.Coordinator eng = new BrightnessEngine.Coordinator(
                    () -> 1000L, prefs, main, prodWorker, hw, sink);
            eng.bindServer(new Object(), true);
            assertFalse("Rejected executor must clear hwProbeInFlight", eng.isHwProbeInFlight());
            assertEquals(BrightnessPolicy.Hardware.UNAVAILABLE, eng.snapshot().hardware);
            assertFalse(logs.isEmpty());
            assertFalse("Log must not leak exception message details", logs.get(0).contains("secret=abc"));
            assertTrue(logs.get(0).contains("RejectedExecutionException"));

            // Subsequent probe succeeds once executor accepts work again.
            reject[0] = false;
            eng.setTrayOpen(true);
            assertFalse(eng.isHwProbeInFlight());
            assertEquals(BrightnessPolicy.Hardware.IDLE, eng.snapshot().hardware);
            assertEquals(1, hw.workerProbes);
        } finally {
            exec.shutdownNow();
        }
    }

    @Test public void m3StaleLifecycleGenLeavesTvdClientNullOrUnchanged() {
        Queue<Runnable> mainQueue = new ArrayDeque<>();
        BrightnessEngine.MainExecutor queuedMain = new BrightnessEngine.MainExecutor() {
            @Override public boolean isMain() { return false; }
            @Override public void post(Runnable r) { mainQueue.add(r); }
            @Override public boolean runSync(Runnable r, long timeoutMs) { r.run(); return true; }
        };
        FakePrefs prefs = new FakePrefs();
        FakeWorker worker = new FakeWorker();
        FakeHw hw = new FakeHw();
        FakeSink sink = new FakeSink();
        BrightnessEngine.Coordinator eng = new BrightnessEngine.Coordinator(
                () -> 1000L, prefs, queuedMain, worker, hw, sink);

        // (a) Unguarded stale bind leaves client reference null.
        Object[] assigned = {null};
        Object staleClient = new Object();
        eng.bindServer(staleClient, true, null, () -> assigned[0] = staleClient);
        eng.clearServer(staleClient);
        while (!mainQueue.isEmpty()) mainQueue.poll().run();
        assertNull("Stale lifecycleGen must leave tvdClient null", assigned[0]);
        assertFalse(eng.isServiceBound());

        // (b) Permitting guard with stale lifecycleGen leaves existing client reference unchanged.
        Object existing = new Object();
        Object stale2 = new Object();
        assigned[0] = existing;
        eng.bindServer(stale2, true, apply -> { apply.run(); return true; }, () -> assigned[0] = stale2);
        eng.clearServer(stale2);
        while (!mainQueue.isEmpty()) mainQueue.poll().run();
        assertSame("Stale lifecycleGen must leave existing tvdClient unchanged", existing, assigned[0]);
        assertFalse(eng.isServiceBound());
    }

    @Test public void startupPrefLoadRejectionPreservesDurableHwMarkerUntilLoadedAndReconciled() {
        // (a) Reject initial start() submission; let subsequent submissions succeed (capability unavailable).
        boolean[] reject = {true};
        Queue<Runnable> tasks = new ArrayDeque<>();
        List<Runnable> scheduled = new ArrayList<>();
        BrightnessEngine.Worker flakyWorker = new BrightnessEngine.Worker() {
            @Override public void execute(Runnable r) {
                if (reject[0]) {
                    throw new java.util.concurrent.RejectedExecutionException("startup rejected");
                }
                tasks.add(r);
            }
            @Override public Object schedule(Runnable r, long delayMs) { scheduled.add(r); return r; }
            @Override public void cancel(Object handle) { scheduled.remove(handle); }
            void flush() {
                while (!tasks.isEmpty()) tasks.poll().run();
            }
        };
        FakePrefs prefs = new FakePrefs();
        prefs.percent = 40;
        prefs.hwPending = true;
        FakeMain main = new FakeMain();
        FakeHw hw = new FakeHw();
        hw.capable = false;
        FakeSink sink = new FakeSink();
        sink.canOv = true;
        BrightnessEngine.Coordinator eng = new BrightnessEngine.Coordinator(
                () -> 1000L, prefs, main, flakyWorker, hw, sink);

        eng.start(); // rejected!
        assertFalse(eng.isPrefsLoaded());
        assertTrue(prefs.hwPending);

        // Executor accepts again; reset runs before prefs load completes -> must NOT overwrite hwPending=false.
        reject[0] = false;
        assertTrue(eng.reset(false).isOk());
        assertFalse("Prefs load is queued, not yet finished", eng.isPrefsLoaded());
        assertTrue("Durable marker must stay true while prefs are unloaded", prefs.hwPending);
        assertTrue(eng.isPendingHwReset());
        assertEquals(BrightnessPolicy.Hardware.UNCERTAIN, eng.snapshot().hardware);

        // Flush load task: hwPending stays true and status remains UNCERTAIN since hardware is unavailable.
        while (!tasks.isEmpty()) tasks.poll().run();
        assertTrue(eng.isPrefsLoaded());
        assertTrue(prefs.hwPending);
        assertTrue(eng.isPendingHwReset());
        assertEquals(BrightnessPolicy.Hardware.UNCERTAIN, eng.snapshot().hardware);

        // (b) When hardware IS capable, marker is only cleared AFTER prefs load AND hw.reset() succeed.
        reject[0] = true;
        FakePrefs prefs2 = new FakePrefs();
        prefs2.percent = 50;
        prefs2.hwPending = true;
        FakeHw hw2 = new FakeHw();
        hw2.capable = true;
        hw2.cachedCapable = true;
        BrightnessEngine.Coordinator eng2 = new BrightnessEngine.Coordinator(
                () -> 1000L, prefs2, main, flakyWorker, hw2, sink);
        eng2.start(); // rejected
        assertFalse(eng2.isPrefsLoaded());
        reject[0] = false;
        eng2.bindServer(new Object(), true); // queues load retry + probe
        assertFalse(eng2.isPrefsLoaded());
        assertTrue(eng2.reset(false).isOk());
        assertTrue("Must not overwrite durable marker before load+reconcile", prefs2.hwPending);
        assertTrue("Must not dispatch reset before load finishes", hw2.calls.isEmpty());
        assertTrue(eng2.isPendingHwReset());

        while (!tasks.isEmpty()) tasks.poll().run();
        assertTrue(eng2.isPrefsLoaded());
        assertEquals(List.of("reset"), hw2.calls);
        assertFalse(eng2.isPendingHwReset());
        assertFalse("Durable marker clears only after prefs load and hw.reset() succeed", prefs2.hwPending);
        assertEquals(BrightnessPolicy.Hardware.IDLE, eng2.snapshot().hardware);

        // (c) Continued rejection during reset still leaves marker untouched; later trigger retries cleanly.
        reject[0] = true;
        FakePrefs prefs3 = new FakePrefs();
        prefs3.hwPending = true;
        BrightnessEngine.Coordinator eng3 = new BrightnessEngine.Coordinator(
                () -> 1000L, prefs3, main, flakyWorker, hw, sink);
        eng3.start(); // rejected
        assertTrue(eng3.reset(false).isOk()); // still rejected
        assertFalse(eng3.isPrefsLoaded());
        assertTrue(prefs3.hwPending);
        assertTrue(eng3.isPendingHwReset());
        reject[0] = false;
        eng3.setTrayOpen(true); // next eligible trigger retries load
        while (!tasks.isEmpty()) tasks.poll().run();
        assertTrue(eng3.isPrefsLoaded());
        assertTrue(prefs3.hwPending);
        assertTrue(eng3.isPendingHwReset());
    }

    @Test public void permissionChangeSaveDuringResetDoesNotBlockMarkerClearButRealWriteDoes() {
        List<Runnable> tasks = new ArrayList<>();
        List<Runnable> scheduled = new ArrayList<>();
        BrightnessEngine.Worker manualWorker = new BrightnessEngine.Worker() {
            @Override public void execute(Runnable r) { tasks.add(r); }
            @Override public Object schedule(Runnable r, long delayMs) { scheduled.add(r); return r; }
            @Override public void cancel(Object handle) { scheduled.remove(handle); }
        };
        FakePrefs prefs = new FakePrefs();
        prefs.hwPending = true;
        FakeMain main = new FakeMain();
        FakeHw hw = new FakeHw();
        hw.capable = true;
        FakeSink sink = new FakeSink();
        sink.canOv = false;
        BrightnessEngine.Coordinator eng = new BrightnessEngine.Coordinator(
                () -> 1000L, prefs, main, manualWorker, hw, sink);
        eng.start();
        while (!tasks.isEmpty()) tasks.remove(0).run();
        eng.bindServer(new Object(), true);
        while (!tasks.isEmpty()) tasks.remove(0).run();
        eng.setHomeVisible(true);

        // (a) Permission-change save while reset is in flight must NOT bump hwWriteSeq.
        assertTrue(eng.reset(false).isOk());
        assertEquals(2, tasks.size());
        Runnable persistResetTask = tasks.remove(0);
        Runnable hwResetTask = tasks.remove(0);

        sink.canOv = true;
        eng.onPermissionChanged();
        assertEquals(1, tasks.size());
        Runnable permSaveTask = tasks.remove(0);

        persistResetTask.run();
        permSaveTask.run();
        hwResetTask.run(); // succeeds, queues persistClearHwAsync(resetSeq)
        assertEquals(1, tasks.size());
        Runnable clearMarkerTask = tasks.remove(0);
        clearMarkerTask.run();
        assertFalse("Permission-change save must not prevent reset from clearing durable marker",
                prefs.hwPending);
        assertTrue(prefs.everGranted);

        // (b) Delayed permission-change save arriving after clearMarkerTask must not re-enable hwPending.
        eng.setPercent(50, false);
        while (!tasks.isEmpty()) tasks.remove(0).run();
        List<Runnable> copy = new ArrayList<>(scheduled);
        scheduled.clear();
        for (Runnable r : copy) r.run();
        while (!tasks.isEmpty()) tasks.remove(0).run();
        assertTrue(prefs.hwPending);

        assertTrue(eng.reset(false).isOk());
        Runnable persistResetTask2 = tasks.remove(0);
        Runnable hwResetTask2 = tasks.remove(0);
        eng.onPermissionChanged();
        Runnable delayedPermSave = tasks.remove(0);
        persistResetTask2.run();
        hwResetTask2.run();
        Runnable clearMarkerTask2 = tasks.remove(0);
        clearMarkerTask2.run();
        delayedPermSave.run();
        assertFalse("Delayed permission-change save must not restore hwPending after clear",
                prefs.hwPending);

        // (c) Concurrent real hardware write STILL bumps hwWriteSeq and blocks stale clear.
        eng.setPercent(50, false);
        while (!tasks.isEmpty()) tasks.remove(0).run();
        copy = new ArrayList<>(scheduled);
        scheduled.clear();
        for (Runnable r : copy) r.run();
        while (!tasks.isEmpty()) tasks.remove(0).run();
        assertTrue(prefs.hwPending);

        assertTrue(eng.reset(false).isOk());
        Runnable persistResetTask3 = tasks.remove(0);
        Runnable hwResetTask3 = tasks.remove(0);
        persistResetTask3.run();
        hwResetTask3.run();
        Runnable staleClearTask = tasks.remove(0);

        eng.setPercent(40, false);
        while (!tasks.isEmpty()) tasks.remove(0).run();
        copy = new ArrayList<>(scheduled);
        scheduled.clear();
        for (Runnable r : copy) r.run();
        while (!tasks.isEmpty()) tasks.remove(0).run();
        assertTrue(prefs.hwPending);

        staleClearTask.run();
        assertTrue("Real hardware write must still block stale reset clear", prefs.hwPending);
    }

    @Test public void rejectedScheduleClearsQueuedWriteAndRecoversAutomatically() {
        long[] now = {1000L};
        boolean[] rejectSchedule = {true};
        Queue<Runnable> tasks = new ArrayDeque<>();
        List<Runnable> scheduled = new ArrayList<>();
        BrightnessEngine.Worker worker = new BrightnessEngine.Worker() {
            @Override public void execute(Runnable r) { tasks.add(r); }
            @Override public Object schedule(Runnable r, long delayMs) {
                if (rejectSchedule[0]) return null; // matches createExecutorWorker rejection behavior
                scheduled.add(r);
                return r;
            }
            @Override public void cancel(Object handle) { scheduled.remove(handle); }
        };
        FakePrefs prefs = new FakePrefs();
        FakeMain main = new FakeMain();
        FakeHw hw = new FakeHw();
        hw.capable = true;
        FakeSink sink = new FakeSink();
        sink.canOv = true;
        BrightnessEngine.Coordinator eng = new BrightnessEngine.Coordinator(
                () -> now[0], prefs, main, worker, hw, sink);
        eng.start();
        while (!tasks.isEmpty()) tasks.poll().run();
        eng.bindServer(new Object(), true);
        while (!tasks.isEmpty()) tasks.poll().run();
        eng.setHomeVisible(true);

        // Queue a write while schedule() rejects (returns null).
        assertTrue(eng.setPercent(50, false).isOk());
        while (!tasks.isEmpty()) tasks.poll().run();
        assertFalse("Rejected schedule() must clear queuedHwValue (not leave it stranded)",
                eng.hasQueuedHwWrite());
        assertTrue(hw.calls.isEmpty());
        assertEquals(BrightnessPolicy.Hardware.UNAVAILABLE, eng.snapshot().hardware);

        // Allow scheduler to accept again; next probe recovers and schedules automatically.
        rejectSchedule[0] = false;
        now[0] += BrightnessEngine.HW_PROBE_CACHE_MS + 1L;
        eng.setTrayOpen(true);
        while (!tasks.isEmpty()) tasks.poll().run();
        assertTrue("Recovery probe must re-schedule the pending write", eng.hasQueuedHwWrite());
        assertEquals(1, scheduled.size());

        List<Runnable> copy = new ArrayList<>(scheduled);
        scheduled.clear();
        for (Runnable r : copy) r.run();
        while (!tasks.isEmpty()) tasks.poll().run();
        assertEquals(List.of("set:128"), hw.calls);
        assertEquals(BrightnessPolicy.Hardware.WRITTEN, eng.snapshot().hardware);
    }

    @Test public void rejectedOverlayGrantDispatchDoesNotConsumeOneShotAttempt() {
        boolean[] rejectExec = {false};
        Queue<Runnable> tasks = new ArrayDeque<>();
        List<Runnable> scheduled = new ArrayList<>();
        BrightnessEngine.Worker worker = new BrightnessEngine.Worker() {
            @Override public void execute(Runnable r) {
                if (rejectExec[0]) {
                    throw new java.util.concurrent.RejectedExecutionException("grant rejected");
                }
                tasks.add(r);
            }
            @Override public Object schedule(Runnable r, long delayMs) { scheduled.add(r); return r; }
            @Override public void cancel(Object handle) { scheduled.remove(handle); }
        };
        FakePrefs prefs = new FakePrefs();
        FakeMain main = new FakeMain();
        FakeHw hw = new FakeHw();
        hw.capable = true;
        FakeSink sink = new FakeSink();
        sink.canOv = false;
        BrightnessEngine.Coordinator eng = new BrightnessEngine.Coordinator(
                () -> 1000L, prefs, main, worker, hw, sink);
        eng.start();
        while (!tasks.isEmpty()) tasks.poll().run();
        eng.bindServer(new Object(), true);
        while (!tasks.isEmpty()) tasks.poll().run();
        eng.setHomeVisible(true);
        assertTrue(eng.canOfferOverlayGrant());

        // Reject first overlay-grant dispatch: grantInFlight clears and attempt remains unconsumed.
        rejectExec[0] = true;
        eng.requestOverlayGrant();
        assertFalse("Rejected dispatch must not consume one-shot attempt", eng.wasOverlayGrantAttempted());
        assertFalse("Rejected dispatch must not persist attempted=true", prefs.grantAttempted);
        assertTrue("grantInFlight must be cleared so overlay grant stays offerable",
                eng.canOfferOverlayGrant());
        assertTrue(hw.calls.isEmpty());

        // Allow retry: invokes hardware cleanly and consumes the one-shot attempt.
        rejectExec[0] = false;
        eng.requestOverlayGrant();
        while (!tasks.isEmpty()) tasks.poll().run();
        assertEquals(List.of("grant"), hw.calls);
        assertTrue(eng.wasOverlayGrantAttempted());
        assertTrue(prefs.grantAttempted);
        assertFalse(eng.canOfferOverlayGrant());
    }

    @Test public void probeSuccessWhilePrefsUnloadedDefersResetUntilPrefLoadCompletes() {
        boolean[] rejectStart = {true};
        List<Runnable> tasks = new ArrayList<>();
        BrightnessEngine.Worker worker = new BrightnessEngine.Worker() {
            @Override public void execute(Runnable r) {
                if (rejectStart[0]) {
                    throw new java.util.concurrent.RejectedExecutionException("startup rejected");
                }
                tasks.add(r);
            }
            @Override public Object schedule(Runnable r, long delayMs) { return r; }
            @Override public void cancel(Object handle) {}
        };
        FakePrefs prefs = new FakePrefs();
        prefs.percent = 50;
        prefs.hwPending = true;
        FakeMain main = new FakeMain();
        FakeHw hw = new FakeHw();
        hw.capable = true;
        FakeSink sink = new FakeSink();
        sink.canOv = true;
        BrightnessEngine.Coordinator eng = new BrightnessEngine.Coordinator(
                () -> 1000L, prefs, main, worker, hw, sink);

        // 1. Reject initial startup pref load.
        eng.start();
        assertFalse(eng.isPrefsLoaded());
        assertTrue(prefs.hwPending);

        // 2. Allow worker submissions; bind queues [retryPrefLoad, probe].
        rejectStart[0] = false;
        eng.bindServer(new Object(), true);
        assertEquals(2, tasks.size());
        Runnable retryLoadTask = tasks.remove(0);
        Runnable probeTask = tasks.remove(0);

        // 3. Trigger reset while prefs are still unloaded -> pendingHwReset=true, UNCERTAIN.
        assertTrue(eng.reset(false).isOk());
        assertFalse(eng.isPrefsLoaded());
        assertTrue(eng.isPendingHwReset());
        assertEquals(BrightnessPolicy.Hardware.UNCERTAIN, eng.snapshot().hardware);
        assertTrue(prefs.hwPending);
        assertTrue(hw.calls.isEmpty());

        // 4. Let capability probe succeed while prefs are still unloaded.
        probeTask.run();
        assertTrue("Probe completed and hardware is now cached capable", hw.cachedCapable);
        assertFalse("Prefs must still be unloaded", eng.isPrefsLoaded());
        assertTrue("hw.reset() must NOT dispatch before prefs load finishes", hw.calls.isEmpty());
        assertTrue("Durable hwPending marker must NOT clear before prefs load", prefs.hwPending);
        assertTrue("pendingHwReset must remain set until load finishes", eng.isPendingHwReset());
        assertEquals(BrightnessPolicy.Hardware.UNCERTAIN, eng.snapshot().hardware);

        // 5. Let retry pref load finish (reads saved hwPending=true) -> reset dispatches and clears marker.
        retryLoadTask.run();
        assertTrue(eng.isPrefsLoaded());
        while (!tasks.isEmpty()) tasks.remove(0).run();
        assertEquals(List.of("reset"), hw.calls);
        assertFalse(eng.isPendingHwReset());
        assertFalse("Durable marker clears cleanly after load + reset", prefs.hwPending);
        assertEquals(BrightnessPolicy.Hardware.IDLE, eng.snapshot().hardware);
    }

    @Test public void rejectedScheduleOnOwnedHardwareAt100RecoversAutomatically() {
        long[] now = {1000L};
        boolean[] rejectSchedule = {false};
        Queue<Runnable> tasks = new ArrayDeque<>();
        List<Runnable> scheduled = new ArrayList<>();
        BrightnessEngine.Worker worker = new BrightnessEngine.Worker() {
            @Override public void execute(Runnable r) { tasks.add(r); }
            @Override public Object schedule(Runnable r, long delayMs) {
                if (rejectSchedule[0]) return null;
                scheduled.add(r);
                return r;
            }
            @Override public void cancel(Object handle) { scheduled.remove(handle); }
        };
        FakePrefs prefs = new FakePrefs();
        FakeMain main = new FakeMain();
        FakeHw hw = new FakeHw();
        hw.capable = true;
        FakeSink sink = new FakeSink();
        sink.canOv = true;
        BrightnessEngine.Coordinator eng = new BrightnessEngine.Coordinator(
                () -> now[0], prefs, main, worker, hw, sink);
        eng.start();
        while (!tasks.isEmpty()) tasks.poll().run();
        eng.bindServer(new Object(), true);
        while (!tasks.isEmpty()) tasks.poll().run();
        eng.setHomeVisible(true);

        // Dim to 50% first so hardware is owned (hwMayBeAdjusted=true, WRITTEN).
        assertTrue(eng.setPercent(50, false).isOk());
        while (!tasks.isEmpty()) tasks.poll().run();
        List<Runnable> copy = new ArrayList<>(scheduled);
        scheduled.clear();
        for (Runnable r : copy) r.run();
        while (!tasks.isEmpty()) tasks.poll().run();
        assertEquals(BrightnessPolicy.Hardware.WRITTEN, eng.snapshot().hardware);
        assertTrue(eng.hasHardwareOwnership());
        hw.calls.clear();

        // Return to 100% while schedule() rejects (returns null).
        rejectSchedule[0] = true;
        hw.nextSet = new TvdClient.Result(true, true, 200,
                "{\"ok\":true,\"value\":255,\"systemValue\":255,\"mode\":0}");
        assertTrue(eng.setPercent(100, false).isOk());
        while (!tasks.isEmpty()) tasks.poll().run();
        assertFalse(eng.hasQueuedHwWrite());
        assertTrue(eng.isHwWritePendingRecovery());
        assertTrue(hw.calls.isEmpty());
        assertEquals(BrightnessPolicy.Hardware.UNCERTAIN, eng.snapshot().hardware);

        // Recover scheduler and probe WITHOUT issuing another explicit setPercent command.
        rejectSchedule[0] = false;
        now[0] += BrightnessEngine.HW_PROBE_CACHE_MS + 1L;
        eng.setTrayOpen(true);
        while (!tasks.isEmpty()) tasks.poll().run();
        assertTrue("Recovery probe must schedule 100% (255) write", eng.hasQueuedHwWrite());
        assertEquals(1, scheduled.size());

        copy = new ArrayList<>(scheduled);
        scheduled.clear();
        for (Runnable r : copy) r.run();
        while (!tasks.isEmpty()) tasks.poll().run();
        assertEquals(List.of("set:255"), hw.calls);
        assertEquals(BrightnessPolicy.Hardware.WRITTEN, eng.snapshot().hardware);
        assertFalse("Recovery flag clears once write completes cleanly", eng.isHwWritePendingRecovery());
    }

    @Test public void pendingHwResetTakesPriorityOverHwWritePendingRecovery() {
        long[] now = {1000L};
        boolean[] rejectSchedule = {false};
        Queue<Runnable> tasks = new ArrayDeque<>();
        List<Runnable> scheduled = new ArrayList<>();
        BrightnessEngine.Worker worker = new BrightnessEngine.Worker() {
            @Override public void execute(Runnable r) { tasks.add(r); }
            @Override public Object schedule(Runnable r, long delayMs) {
                if (rejectSchedule[0]) return null;
                scheduled.add(r);
                return r;
            }
            @Override public void cancel(Object handle) { scheduled.remove(handle); }
        };
        FakePrefs prefs = new FakePrefs();
        FakeMain main = new FakeMain();
        FakeHw hw = new FakeHw();
        hw.capable = true;
        FakeSink sink = new FakeSink();
        sink.canOv = true;
        BrightnessEngine.Coordinator eng = new BrightnessEngine.Coordinator(
                () -> now[0], prefs, main, worker, hw, sink);
        eng.start();
        while (!tasks.isEmpty()) tasks.poll().run();
        eng.bindServer(new Object(), true);
        while (!tasks.isEmpty()) tasks.poll().run();
        eng.setHomeVisible(true);

        // Dim to 50% so hardware is owned.
        assertTrue(eng.setPercent(50, false).isOk());
        while (!tasks.isEmpty()) tasks.poll().run();
        List<Runnable> copy = new ArrayList<>(scheduled);
        scheduled.clear();
        for (Runnable r : copy) r.run();
        while (!tasks.isEmpty()) tasks.poll().run();
        assertTrue(eng.hasHardwareOwnership());
        hw.calls.clear();

        // Reject schedule on a subsequent write -> sets hwWritePendingRecovery=true.
        rejectSchedule[0] = true;
        assertTrue(eng.setPercent(40, false).isOk());
        while (!tasks.isEmpty()) tasks.poll().run();
        assertTrue(eng.isHwWritePendingRecovery());

        // Capability drops temporarily -> reset keeps pendingHwReset=true alongside hwWritePendingRecovery=true.
        hw.capable = false;
        now[0] += BrightnessEngine.HW_PROBE_CACHE_MS + 1L;
        eng.setTrayOpen(true);
        while (!tasks.isEmpty()) tasks.poll().run();
        assertTrue(eng.reset(false).isOk());
        assertTrue(eng.isPendingHwReset());
        assertTrue(eng.isHwWritePendingRecovery());
        assertTrue(hw.calls.isEmpty());

        // Capability & scheduler recover -> reset takes priority over hwWritePendingRecovery.
        rejectSchedule[0] = false;
        hw.capable = true;
        now[0] += BrightnessEngine.HW_PROBE_CACHE_MS + 1L;
        eng.setTrayOpen(false);
        eng.setTrayOpen(true);
        while (!tasks.isEmpty()) tasks.poll().run();
        assertEquals(List.of("reset"), hw.calls);
        assertFalse(eng.isPendingHwReset());
        assertFalse(eng.isHwWritePendingRecovery());
        assertEquals(BrightnessPolicy.Hardware.IDLE, eng.snapshot().hardware);
        assertFalse(prefs.hwPending);
    }

    @Test public void overlayGrantPersistsAttemptedSynchronouslyBeforeHardwareCallAndSkipsOnFailure() {
        // (a) Ordering with a queued (non-inline) MainExecutor: save(attempted=true) completes strictly before grantOverlay().
        List<String> events = new ArrayList<>();
        List<String> logs = new ArrayList<>();
        Queue<Runnable> mainQueue = new ArrayDeque<>();
        Queue<Runnable> tasks = new ArrayDeque<>();
        BrightnessEngine.MainExecutor queuedMain = new BrightnessEngine.MainExecutor() {
            @Override public boolean isMain() { return true; }
            @Override public void post(Runnable r) { mainQueue.add(r); }
            @Override public boolean runSync(Runnable r, long timeoutMs) { r.run(); return true; }
        };
        BrightnessEngine.Worker worker = new BrightnessEngine.Worker() {
            @Override public void execute(Runnable r) { tasks.add(r); }
            @Override public Object schedule(Runnable r, long delayMs) { return r; }
            @Override public void cancel(Object handle) {}
        };
        boolean[] failSave = {false};
        boolean[] throwSave = {false};
        boolean[] savedAttempted = {false};
        BrightnessEngine.Prefs orderedPrefs = new BrightnessEngine.Prefs() {
            @Override public int loadPercent() { return 100; }
            @Override public boolean loadHwPending() { return false; }
            @Override public boolean loadGrantAttempted() { return savedAttempted[0]; }
            @Override public boolean loadEverGranted() { return false; }
            @Override public boolean save(int p, boolean hw, boolean att, boolean gr) {
                if (throwSave[0]) throw new IllegalStateException("disk full secret=xyz");
                if (failSave[0]) {
                    events.add("save:fail:att=" + att);
                    return false;
                }
                savedAttempted[0] = att;
                events.add("save:ok:att=" + att);
                return true;
            }
        };
        final BrightnessEngine.Coordinator[] engRef = new BrightnessEngine.Coordinator[1];
        BrightnessEngine.HardwarePort orderedHw = new BrightnessEngine.HardwarePort() {
            boolean cap;
            @Override public boolean isCapableCached() { return cap; }
            @Override public boolean probeCapable() { cap = true; return true; }
            @Override public TvdClient.Result setValue(int v) { return TvdClient.Result.unhandled(); }
            @Override public TvdClient.Result reset() { return TvdClient.Result.unhandled(); }
            @Override public TvdClient.Result grantOverlay() {
                events.add("grant:memAtt=" + engRef[0].wasOverlayGrantAttempted() + ":diskAtt=" + savedAttempted[0]);
                return new TvdClient.Result(true, true, 200, "{\"ok\":true}");
            }
        };
        FakeSink sink = new FakeSink();
        sink.canOv = false;
        BrightnessEngine.Coordinator eng = new BrightnessEngine.Coordinator(
                () -> 1000L, orderedPrefs, queuedMain, worker, orderedHw, sink, "testepoch", logs::add);
        engRef[0] = eng;

        eng.start();
        while (!tasks.isEmpty()) tasks.poll().run();
        while (!mainQueue.isEmpty()) mainQueue.poll().run();
        eng.bindServer(new Object(), true);
        while (!tasks.isEmpty()) tasks.poll().run();
        while (!mainQueue.isEmpty()) mainQueue.poll().run();
        eng.setHomeVisible(true);
        while (!mainQueue.isEmpty()) mainQueue.poll().run();
        assertTrue(eng.canOfferOverlayGrant());

        // Execute accepted worker runnable WITHOUT draining mainQueue.
        eng.requestOverlayGrant();
        assertEquals(1, tasks.size());
        tasks.poll().run();
        assertEquals("prefs.save(attempted=true) must commit strictly before hw.grantOverlay() without main.post()",
                List.of("save:ok:att=true", "grant:memAtt=true:diskAtt=true"), events);
        assertTrue(eng.wasOverlayGrantAttempted());
        while (!mainQueue.isEmpty()) mainQueue.poll().run();
        while (!tasks.isEmpty()) tasks.poll().run();

        // (b) Failed persistence (returns false) skips hw.grantOverlay(), rolls back grantAttempted, clears grantInFlight.
        events.clear();
        logs.clear();
        savedAttempted[0] = false;
        failSave[0] = true;
        BrightnessEngine.Coordinator eng2 = new BrightnessEngine.Coordinator(
                () -> 1000L, orderedPrefs, new FakeMain(), worker, orderedHw, sink, "testepoch2", logs::add);
        engRef[0] = eng2;
        eng2.start();
        while (!tasks.isEmpty()) tasks.poll().run();
        eng2.bindServer(new Object(), true);
        while (!tasks.isEmpty()) tasks.poll().run();
        eng2.setHomeVisible(true);
        eng2.requestOverlayGrant();
        while (!tasks.isEmpty()) tasks.poll().run();
        assertEquals(List.of("save:fail:att=true"), events);
        assertFalse("Rolled back when no prior persisted attempt existed", eng2.wasOverlayGrantAttempted());
        assertFalse(savedAttempted[0]);
        assertTrue("grantInFlight must be cleared on save failure", eng2.canOfferOverlayGrant());
        assertTrue(eng2.isStorageFailed());
        assertFalse(logs.isEmpty());

        // (c) Throwing persistence skips hw.grantOverlay(), rolls back, logs exception class without secret.
        events.clear();
        logs.clear();
        failSave[0] = false;
        throwSave[0] = true;
        eng2.requestOverlayGrant();
        while (!tasks.isEmpty()) tasks.poll().run();
        assertTrue("hw.grantOverlay() must not run when save throws", events.isEmpty());
        assertFalse(eng2.wasOverlayGrantAttempted());
        assertTrue(eng2.canOfferOverlayGrant());
        assertTrue(logs.get(0).contains("IllegalStateException"));
        assertFalse("Log must not leak exception message secrets", logs.get(0).contains("secret=xyz"));

        // (d) !prefsLoaded when accepted worker runnable executes skips save and hw.grantOverlay() and clears grantInFlight.
        events.clear();
        throwSave[0] = false;
        List<Runnable> heldTasks = new ArrayList<>();
        BrightnessEngine.Worker heldWorker = new BrightnessEngine.Worker() {
            @Override public void execute(Runnable r) { heldTasks.add(r); }
            @Override public Object schedule(Runnable r, long delayMs) { return r; }
            @Override public void cancel(Object handle) {}
        };
        BrightnessEngine.Coordinator eng3 = new BrightnessEngine.Coordinator(
                () -> 1000L, orderedPrefs, new FakeMain(), heldWorker, orderedHw, sink, "testepoch3", logs::add);
        engRef[0] = eng3;
        eng3.start(); // [0] = prefLoad (held!)
        eng3.bindServer(new Object(), true); // [1] = probe
        Runnable loadTask = heldTasks.remove(0);
        Runnable probeTask = heldTasks.remove(0);
        probeTask.run(); // hardware eligible while prefsLoaded is still false
        eng3.setHomeVisible(true);
        eng3.requestOverlayGrant();
        assertEquals(1, heldTasks.size());
        heldTasks.remove(0).run(); // executes while !prefsLoaded
        assertTrue("Must not persist or call grantOverlay while !prefsLoaded", events.isEmpty());
        assertFalse(eng3.wasOverlayGrantAttempted());
        assertTrue("grantInFlight must be cleared when !prefsLoaded", eng3.canOfferOverlayGrant());
        loadTask.run();
        assertTrue(eng3.isPrefsLoaded());
    }

    @Test public void queuedOverlayGrantAbortsIfPrefLoadRevealsPersistedAttempt() {
        List<Runnable> tasks = new ArrayList<>();
        BrightnessEngine.Worker worker = new BrightnessEngine.Worker() {
            @Override public void execute(Runnable r) { tasks.add(r); }
            @Override public Object schedule(Runnable r, long delayMs) { return r; }
            @Override public void cancel(Object handle) {}
        };
        FakePrefs prefs = new FakePrefs();
        prefs.grantAttempted = true;
        FakeMain main = new FakeMain();
        FakeHw hw = new FakeHw();
        hw.capable = true;
        FakeSink sink = new FakeSink();
        sink.canOv = false;
        BrightnessEngine.Coordinator eng = new BrightnessEngine.Coordinator(
                () -> 1000L, prefs, main, worker, hw, sink);

        eng.start(); // [0] = prefLoad (held!)
        eng.bindServer(new Object(), true); // [1] = probe
        Runnable loadTask = tasks.remove(0);
        Runnable probeTask = tasks.remove(0);
        probeTask.run(); // hardware eligible while !prefsLoaded
        eng.setHomeVisible(true);

        // Queue overlay grant before preference load completes.
        eng.requestOverlayGrant();
        assertEquals(1, tasks.size());
        Runnable grantTask = tasks.remove(0);
        assertTrue(eng.isGrantInFlight());

        // Complete preference load with persisted grantAttempted = true.
        loadTask.run();
        assertTrue(eng.isPrefsLoaded());
        assertTrue(eng.wasOverlayGrantAttempted());

        // Run the queued grant worker -> must abort without saving or calling hw.grantOverlay(), and clear grantInFlight.
        grantTask.run();
        assertTrue("hw.grantOverlay() must not be called when load revealed prior attempt", hw.calls.isEmpty());
        assertEquals("No redundant prefs.save() should run on aborted grant", 0, prefs.saves);
        assertTrue(eng.wasOverlayGrantAttempted());
        assertFalse("grantInFlight must be cleared", eng.isGrantInFlight());
        assertFalse(eng.canOfferOverlayGrant());
    }

    @Test public void noOwnershipResetOnInitialLoadClearsHwWritePendingRecoveryAndBlocks255Write() {
        long[] now = {1000L};
        boolean[] rejectStart = {true};
        List<Runnable> tasks = new ArrayList<>();
        List<Runnable> scheduled = new ArrayList<>();
        BrightnessEngine.Worker worker = new BrightnessEngine.Worker() {
            @Override public void execute(Runnable r) {
                if (rejectStart[0]) {
                    throw new java.util.concurrent.RejectedExecutionException("startup rejected");
                }
                tasks.add(r);
            }
            @Override public Object schedule(Runnable r, long delayMs) { scheduled.add(r); return r; }
            @Override public void cancel(Object handle) { scheduled.remove(handle); }
        };
        FakePrefs prefs = new FakePrefs();
        prefs.hwPending = false;
        FakeMain main = new FakeMain();
        FakeHw hw = new FakeHw();
        hw.capable = true;
        FakeSink sink = new FakeSink();
        sink.canOv = true;
        BrightnessEngine.Coordinator eng = new BrightnessEngine.Coordinator(
                () -> now[0], prefs, main, worker, hw, sink);

        // (a) Reset before prefs load with hwWritePendingRecovery=true -> no 255 write after load or later probe.
        eng.start(); // rejected so prefs remain unloaded
        rejectStart[0] = false;
        eng.bindServer(new Object(), true); // queues [retryLoadTask, probeTask]
        Runnable retryLoadTask = tasks.remove(0);
        Runnable probeTask = tasks.remove(0);
        eng.setHomeVisible(true);

        // Dim to 50% while !prefsLoaded and !capable, then complete probe to arm hwWritePendingRecovery=true.
        assertTrue(eng.setPercent(50, false).isOk());
        probeTask.run();
        assertTrue(eng.isHwWritePendingRecovery());

        // Trigger reset while !prefsLoaded (hwWritePendingRecovery remains true).
        assertTrue(eng.reset(false).isOk());
        assertTrue(eng.isPendingHwReset());
        assertTrue(eng.isHwWritePendingRecovery());

        // Complete initial load with hwPending=false (no ownership).
        retryLoadTask.run();
        while (!tasks.isEmpty()) tasks.remove(0).run();
        assertFalse(eng.isPendingHwReset());
        assertFalse("No-ownership reset resolution must clear hwWritePendingRecovery", eng.isHwWritePendingRecovery());
        assertTrue(hw.calls.isEmpty());

        // Later capability probe succeeds -> must NOT emit an unintended 255 write.
        now[0] += BrightnessEngine.HW_PROBE_CACHE_MS + 1L;
        eng.setTrayOpen(true);
        while (!tasks.isEmpty()) tasks.remove(0).run();
        List<Runnable> copy = new ArrayList<>(scheduled);
        scheduled.clear();
        for (Runnable r : copy) r.run();
        while (!tasks.isEmpty()) tasks.remove(0).run();
        assertTrue("No 255 write may be dispatched after no-ownership reset", hw.calls.isEmpty());
        assertFalse(eng.hasHardwareOwnership());

        // (b) Explicit post-reset dim < 100 while !prefsLoaded is NOT silently discarded when load resolves no ownership.
        rejectStart[0] = true;
        tasks.clear();
        scheduled.clear();
        FakePrefs prefs2 = new FakePrefs();
        prefs2.hwPending = false;
        FakeHw hw2 = new FakeHw();
        hw2.capable = true;
        BrightnessEngine.Coordinator eng2 = new BrightnessEngine.Coordinator(
                () -> now[0], prefs2, main, worker, hw2, sink);
        eng2.start(); // rejected
        rejectStart[0] = false;
        eng2.bindServer(new Object(), true);
        Runnable retryLoad2 = tasks.remove(0);
        Runnable probe2 = tasks.remove(0);
        eng2.setHomeVisible(true);
        assertTrue(eng2.reset(false).isOk());
        assertTrue(eng2.isPendingHwReset());
        probe2.run(); // probe succeeds while !prefsLoaded
        assertTrue(eng2.setPercent(50, false).isOk()); // explicit post-reset dim < 100
        retryLoad2.run(); // resolves no-ownership reset and schedules 50% dim
        while (!tasks.isEmpty()) tasks.remove(0).run();
        assertFalse(eng2.isPendingHwReset());
        assertTrue("Explicit post-reset dim < 100 must be scheduled", eng2.hasQueuedHwWrite());
        copy = new ArrayList<>(scheduled);
        scheduled.clear();
        for (Runnable r : copy) r.run();
        while (!tasks.isEmpty()) tasks.remove(0).run();
        assertEquals(List.of("set:128"), hw2.calls);
    }

    @Test public void probeBeforePrefLoadPreservesPendingDimAndIdleStartupDoesNotWrite255() {
        List<Runnable> tasks = new ArrayList<>();
        List<Runnable> scheduled = new ArrayList<>();
        BrightnessEngine.Worker worker = new BrightnessEngine.Worker() {
            @Override public void execute(Runnable r) { tasks.add(r); }
            @Override public Object schedule(Runnable r, long delayMs) { scheduled.add(r); return r; }
            @Override public void cancel(Object handle) { scheduled.remove(handle); }
        };

        // (a) Dim to 50% before capability discovery and before prefs load -> probe finishes first -> load dispatches 50%.
        FakePrefs prefs = new FakePrefs();
        prefs.hwPending = false;
        FakeMain main = new FakeMain();
        FakeHw hw = new FakeHw();
        hw.capable = true;
        FakeSink sink = new FakeSink();
        sink.canOv = true;
        BrightnessEngine.Coordinator eng = new BrightnessEngine.Coordinator(
                () -> 1000L, prefs, main, worker, hw, sink);
        eng.start(); // [0] = prefLoad (held)
        eng.bindServer(new Object(), true); // [1] = probe
        Runnable loadTask = tasks.remove(0);
        Runnable probeTask = tasks.remove(0);
        eng.setHomeVisible(true);

        assertTrue(eng.setPercent(50, false).isOk());
        assertTrue(hw.calls.isEmpty());
        assertFalse(eng.hasQueuedHwWrite());

        // Probe succeeds while !prefsLoaded -> arms hwWritePendingRecovery=true.
        probeTask.run();
        assertFalse(eng.isPrefsLoaded());
        assertTrue("Probe completing while !prefsLoaded with pending dim must set hwWritePendingRecovery",
                eng.isHwWritePendingRecovery());
        assertTrue(hw.calls.isEmpty());

        // Prefs finish loading -> 50% hardware write dispatches automatically without another explicit command.
        loadTask.run();
        while (!tasks.isEmpty()) tasks.remove(0).run();
        assertTrue(eng.isPrefsLoaded());
        assertTrue("Pending 50% write must be scheduled automatically after load", eng.hasQueuedHwWrite());
        List<Runnable> copy = new ArrayList<>(scheduled);
        scheduled.clear();
        for (Runnable r : copy) r.run();
        while (!tasks.isEmpty()) tasks.remove(0).run();
        assertEquals(List.of("set:128"), hw.calls);
        assertFalse(eng.isHwWritePendingRecovery());
        assertEquals(BrightnessPolicy.Hardware.WRITTEN, eng.snapshot().hardware);

        // (b) Idle 100% unowned startup: probe before prefs load must NOT arm recovery or emit 255.
        tasks.clear();
        scheduled.clear();
        FakePrefs prefs2 = new FakePrefs();
        prefs2.percent = 100;
        prefs2.hwPending = false;
        FakeHw hw2 = new FakeHw();
        hw2.capable = true;
        BrightnessEngine.Coordinator eng2 = new BrightnessEngine.Coordinator(
                () -> 1000L, prefs2, main, worker, hw2, sink);
        eng2.start();
        eng2.bindServer(new Object(), true);
        Runnable loadTask2 = tasks.remove(0);
        Runnable probeTask2 = tasks.remove(0);
        eng2.setHomeVisible(true);

        probeTask2.run();
        assertFalse("Idle 100% unowned startup must not set hwWritePendingRecovery", eng2.isHwWritePendingRecovery());
        loadTask2.run();
        while (!tasks.isEmpty()) tasks.remove(0).run();
        assertFalse(eng2.hasQueuedHwWrite());
        assertTrue("Idle 100% unowned startup must not emit unintended 255 write", hw2.calls.isEmpty());
    }

    @Test public void concurrentMainPersistCannotRegressCommittedGrantAttempted() throws Exception {
        // (a) Main calls onPermissionChanged() while grant worker holds prefsCommitLock inside prefs.save(att=true).
        //     Because grantAttempted=true and snapSeq are updated atomically under prefsLock before prefs.save(),
        //     a real pre-lock att=false capture with reqSeq >= snapSeq is unrepresentable without production test hooks.
        //     Here main's persistAsync receives a strictly higher reqSeq than grant's snapSeq and executes its own
        //     prefs.save() AFTER grant commits (not discarded by reqSeq < prefCommitSeq), verifying the commit path
        //     preserves grantAttempted=true alongside everGranted=true.
        java.util.concurrent.CountDownLatch inGrantSave = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch releaseGrantSave = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean holdFirstTrueSave = new java.util.concurrent.atomic.AtomicBoolean(true);
        java.util.concurrent.atomic.AtomicBoolean persistedAttempted = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicBoolean persistedGranted = new java.util.concurrent.atomic.AtomicBoolean(false);
        List<Boolean> attemptedHistory = java.util.Collections.synchronizedList(new ArrayList<>());

        BrightnessEngine.Prefs interleavePrefs = new BrightnessEngine.Prefs() {
            @Override public int loadPercent() { return 100; }
            @Override public boolean loadHwPending() { return false; }
            @Override public boolean loadGrantAttempted() { return persistedAttempted.get(); }
            @Override public boolean loadEverGranted() { return persistedGranted.get(); }
            @Override public boolean save(int p, boolean hw, boolean att, boolean gr) {
                if (att && holdFirstTrueSave.compareAndSet(true, false)) {
                    inGrantSave.countDown();
                    try {
                        releaseGrantSave.await(3, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                }
                attemptedHistory.add(att);
                persistedAttempted.set(att);
                persistedGranted.set(gr);
                return true;
            }
        };
        List<Runnable> manualTasks = java.util.Collections.synchronizedList(new ArrayList<>());
        BrightnessEngine.Worker manualWorker = new BrightnessEngine.Worker() {
            @Override public void execute(Runnable r) { manualTasks.add(r); }
            @Override public Object schedule(Runnable r, long delayMs) { return r; }
            @Override public void cancel(Object handle) {}
        };
        FakeMain main = new FakeMain();
        FakeHw hw = new FakeHw();
        hw.capable = true;
        FakeSink sink = new FakeSink();
        sink.canOv = false;
        BrightnessEngine.Coordinator eng = new BrightnessEngine.Coordinator(
                () -> 1000L, interleavePrefs, main, manualWorker, hw, sink);
        eng.start();
        while (!manualTasks.isEmpty()) manualTasks.remove(0).run();
        eng.bindServer(new Object(), true);
        while (!manualTasks.isEmpty()) manualTasks.remove(0).run();
        eng.setHomeVisible(true);

        eng.requestOverlayGrant();
        assertEquals(1, manualTasks.size());
        Runnable grantTask = manualTasks.remove(0);

        Thread grantThread = new Thread(grantTask, "grant-worker");
        grantThread.start();
        assertTrue("Grant worker must enter prefs.save(att=true)",
                inGrantSave.await(2, java.util.concurrent.TimeUnit.SECONDS));

        // Main-thread persistAsync runs while grant worker is mid-save (gets higher reqSeq).
        sink.canOv = true;
        eng.onPermissionChanged();
        assertEquals(1, manualTasks.size());
        Runnable mainSaveTask = manualTasks.remove(0);

        // Let grant worker finish committing diskGrantAttempted=true, then run main's higher-seq save.
        releaseGrantSave.countDown();
        grantThread.join(2000L);
        assertFalse(grantThread.isAlive());
        assertTrue(persistedAttempted.get());

        assertEquals(1, attemptedHistory.size());
        mainSaveTask.run();
        assertEquals("Main's higher-seq save must execute rather than be discarded by reqSeq < prefCommitSeq",
                2, attemptedHistory.size());
        while (!manualTasks.isEmpty()) manualTasks.remove(0).run();
        assertTrue("Persisted grantAttempted must remain true after main save", persistedAttempted.get());
        assertTrue(persistedGranted.get());
        assertTrue(eng.wasOverlayGrantAttempted());
        boolean seenTrue = false;
        for (Boolean b : attemptedHistory) {
            if (b) seenTrue = true;
            assertFalse("grantAttempted must never regress from true to false: " + attemptedHistory,
                    seenTrue && !b);
        }

        // (b) Main calls persistAsync BEFORE grant worker acquires prefsLock (older reqSeq < snapSeq); grant commits
        //     true first, and main's queued save runs afterward and is safely discarded by the reqSeq < prefCommitSeq
        //     guard so persisted grantAttempted never regresses to false.
        persistedAttempted.set(false);
        persistedGranted.set(false);
        attemptedHistory.clear();
        holdFirstTrueSave.set(false);
        manualTasks.clear();
        sink.canOv = false;
        BrightnessEngine.Coordinator eng2 = new BrightnessEngine.Coordinator(
                () -> 1000L, interleavePrefs, main, manualWorker, hw, sink);
        eng2.start();
        while (!manualTasks.isEmpty()) manualTasks.remove(0).run();
        eng2.bindServer(new Object(), true);
        while (!manualTasks.isEmpty()) manualTasks.remove(0).run();
        eng2.setHomeVisible(true);

        // Queue main-thread persistAsync first (before grant worker runs) without flipping everGranted.
        eng2.setPercent(50, false);
        Runnable earlierMainSave = manualTasks.remove(0);
        eng2.requestOverlayGrant();
        Runnable grantTask2 = manualTasks.remove(0);

        // Run grant worker to completion (commits grantAttempted=true), then run earlierMainSave afterward.
        grantTask2.run();
        assertTrue(persistedAttempted.get());
        assertEquals(1, attemptedHistory.size());
        earlierMainSave.run();
        assertEquals("Earlier main save (reqSeq < prefCommitSeq) must be discarded by commit guard",
                1, attemptedHistory.size());
        while (!manualTasks.isEmpty()) manualTasks.remove(0).run();
        assertTrue("Earlier main save finishing after grant commit must keep grantAttempted=true",
                persistedAttempted.get());
        assertTrue(eng2.wasOverlayGrantAttempted());
        seenTrue = false;
        for (Boolean b : attemptedHistory) {
            if (b) seenTrue = true;
            assertFalse("grantAttempted must never regress from true to false: " + attemptedHistory,
                    seenTrue && !b);
        }

        // (c) Failed grant save rolls back cleanly inside prefsCommitLock even when main persistAsync runs mid-save.
        java.util.concurrent.CountDownLatch inFailSave = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch releaseFailSave = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean failNextGrantSave = new java.util.concurrent.atomic.AtomicBoolean(true);
        java.util.concurrent.atomic.AtomicBoolean rollbackPersistedAtt = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicBoolean rollbackPersistedGr = new java.util.concurrent.atomic.AtomicBoolean(false);
        BrightnessEngine.Prefs failPrefs = new BrightnessEngine.Prefs() {
            @Override public int loadPercent() { return 100; }
            @Override public boolean loadHwPending() { return false; }
            @Override public boolean loadGrantAttempted() { return false; }
            @Override public boolean loadEverGranted() { return false; }
            @Override public boolean save(int p, boolean hw, boolean att, boolean gr) {
                if (att && failNextGrantSave.compareAndSet(true, false)) {
                    inFailSave.countDown();
                    try {
                        releaseFailSave.await(3, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                    return false;
                }
                rollbackPersistedAtt.set(att);
                rollbackPersistedGr.set(gr);
                return true;
            }
        };
        manualTasks.clear();
        sink.canOv = false;
        BrightnessEngine.Coordinator eng3 = new BrightnessEngine.Coordinator(
                () -> 1000L, failPrefs, main, manualWorker, hw, sink);
        eng3.start();
        while (!manualTasks.isEmpty()) manualTasks.remove(0).run();
        eng3.bindServer(new Object(), true);
        while (!manualTasks.isEmpty()) manualTasks.remove(0).run();
        eng3.setHomeVisible(true);

        eng3.requestOverlayGrant();
        Runnable failGrantTask = manualTasks.remove(0);
        Thread failThread = new Thread(failGrantTask, "grant-fail-worker");
        failThread.start();
        assertTrue(inFailSave.await(2, java.util.concurrent.TimeUnit.SECONDS));

        sink.canOv = true;
        eng3.onPermissionChanged();
        Runnable postFailMainSave = manualTasks.remove(0);

        releaseFailSave.countDown();
        failThread.join(2000L);
        assertFalse(eng3.wasOverlayGrantAttempted());

        postFailMainSave.run();
        assertFalse("Concurrent save after failed-commit rollback must not leak speculative grantAttempted=true",
                rollbackPersistedAtt.get());
        assertTrue(rollbackPersistedGr.get());
        assertFalse(eng3.wasOverlayGrantAttempted());
    }

    @Test public void explicit100BeforeProbeAndPrefLoadPreservesOrClearsByOwnership() {
        List<Runnable> tasks = new ArrayList<>();
        List<Runnable> scheduled = new ArrayList<>();
        BrightnessEngine.Worker worker = new BrightnessEngine.Worker() {
            @Override public void execute(Runnable r) { tasks.add(r); }
            @Override public Object schedule(Runnable r, long delayMs) { scheduled.add(r); return r; }
            @Override public void cancel(Object handle) { scheduled.remove(handle); }
        };
        FakeMain main = new FakeMain();
        FakeSink sink = new FakeSink();
        sink.canOv = true;

        // (a) Durable hwPending=true + 50% -> 100% -> probe(true) -> load => dispatches 255 automatically.
        FakePrefs prefsOwned = new FakePrefs();
        prefsOwned.percent = 50;
        prefsOwned.hwPending = true;
        FakeHw hwOwned = new FakeHw();
        hwOwned.capable = true;
        hwOwned.nextSet = new TvdClient.Result(true, true, 200,
                "{\"ok\":true,\"value\":255,\"systemValue\":255,\"mode\":0}");
        BrightnessEngine.Coordinator engOwned = new BrightnessEngine.Coordinator(
                () -> 1000L, prefsOwned, main, worker, hwOwned, sink);
        engOwned.start();
        engOwned.bindServer(new Object(), true);
        Runnable loadOwned = tasks.remove(0);
        Runnable probeOwned = tasks.remove(0);
        engOwned.setHomeVisible(true);

        assertTrue(engOwned.setPercent(50, false).isOk());
        assertTrue(engOwned.setPercent(100, false).isOk());
        assertTrue("Explicit 100% while !prefsLoaded must retain recovery intent",
                engOwned.isHwWritePendingRecovery());
        assertTrue(hwOwned.calls.isEmpty());

        probeOwned.run();
        assertFalse(engOwned.isPrefsLoaded());
        assertTrue("Probe completing while !prefsLoaded must preserve explicit 100% recovery intent",
                engOwned.isHwWritePendingRecovery());
        assertTrue(hwOwned.calls.isEmpty());

        loadOwned.run();
        while (!tasks.isEmpty()) tasks.remove(0).run();
        assertTrue(engOwned.isPrefsLoaded());
        assertTrue("Durable hwPending=true with explicit 100% intent must schedule 255",
                engOwned.hasQueuedHwWrite());
        List<Runnable> copy = new ArrayList<>(scheduled);
        scheduled.clear();
        for (Runnable r : copy) r.run();
        while (!tasks.isEmpty()) tasks.remove(0).run();
        assertEquals(List.of("set:255"), hwOwned.calls);
        assertFalse(engOwned.isHwWritePendingRecovery());
        assertEquals(BrightnessPolicy.Hardware.WRITTEN, engOwned.snapshot().hardware);

        // (b) Durable hwPending=false + 50% -> 100% -> probe(true) -> load => clears intent, zero 255 write.
        tasks.clear();
        scheduled.clear();
        FakePrefs prefsUnowned = new FakePrefs();
        prefsUnowned.percent = 100;
        prefsUnowned.hwPending = false;
        FakeHw hwUnowned = new FakeHw();
        hwUnowned.capable = true;
        BrightnessEngine.Coordinator engUnowned = new BrightnessEngine.Coordinator(
                () -> 1000L, prefsUnowned, main, worker, hwUnowned, sink);
        engUnowned.start();
        engUnowned.bindServer(new Object(), true);
        Runnable loadUnowned = tasks.remove(0);
        Runnable probeUnowned = tasks.remove(0);
        engUnowned.setHomeVisible(true);

        assertTrue(engUnowned.setPercent(50, false).isOk());
        assertTrue(engUnowned.setPercent(100, false).isOk());
        assertTrue(engUnowned.isHwWritePendingRecovery());
        probeUnowned.run();
        assertTrue(engUnowned.isHwWritePendingRecovery());

        loadUnowned.run();
        while (!tasks.isEmpty()) tasks.remove(0).run();
        assertTrue(engUnowned.isPrefsLoaded());
        assertFalse("Durable hwPending=false must clear explicit 100% recovery intent",
                engUnowned.isHwWritePendingRecovery());
        assertFalse(engUnowned.hasQueuedHwWrite());
        assertTrue("No unintended 255 write when hwPending=false", hwUnowned.calls.isEmpty());
        copy = new ArrayList<>(scheduled);
        scheduled.clear();
        for (Runnable r : copy) r.run();
        while (!tasks.isEmpty()) tasks.remove(0).run();
        assertTrue(hwUnowned.calls.isEmpty());

        // (c) Reverse ordering 50% -> probe(true) -> 100% -> load(hwPending=true) continues to dispatch 255.
        tasks.clear();
        scheduled.clear();
        FakePrefs prefsRev = new FakePrefs();
        prefsRev.percent = 50;
        prefsRev.hwPending = true;
        FakeHw hwRev = new FakeHw();
        hwRev.capable = true;
        hwRev.nextSet = new TvdClient.Result(true, true, 200,
                "{\"ok\":true,\"value\":255,\"systemValue\":255,\"mode\":0}");
        BrightnessEngine.Coordinator engRev = new BrightnessEngine.Coordinator(
                () -> 1000L, prefsRev, main, worker, hwRev, sink);
        engRev.start();
        engRev.bindServer(new Object(), true);
        Runnable loadRev = tasks.remove(0);
        Runnable probeRev = tasks.remove(0);
        engRev.setHomeVisible(true);

        assertTrue(engRev.setPercent(50, false).isOk());
        probeRev.run();
        assertTrue(engRev.isHwWritePendingRecovery());
        assertTrue(engRev.setPercent(100, false).isOk());
        assertTrue("Reverse 100% before load must retain recovery intent without scheduling a racing 255 timer",
                engRev.isHwWritePendingRecovery());
        assertFalse(engRev.hasQueuedHwWrite());
        assertTrue(scheduled.isEmpty());
        assertEquals(BrightnessPolicy.Hardware.IDLE, engRev.snapshot().hardware);
        loadRev.run();
        while (!tasks.isEmpty()) tasks.remove(0).run();
        assertTrue("Durable hwPending=true must schedule 255 once prefs load completes",
                engRev.hasQueuedHwWrite());
        copy = new ArrayList<>(scheduled);
        scheduled.clear();
        for (Runnable r : copy) r.run();
        while (!tasks.isEmpty()) tasks.remove(0).run();
        assertEquals(List.of("set:255"), hwRev.calls);
        assertFalse(engRev.isHwWritePendingRecovery());
        assertEquals(BrightnessPolicy.Hardware.WRITTEN, engRev.snapshot().hardware);
    }

    @Test public void reverseUnowned100OrderingIsDeterministicAcrossTimerOrderings() {
        List<Runnable> tasks = new ArrayList<>();
        List<Runnable> scheduled = new ArrayList<>();
        BrightnessEngine.Worker worker = new BrightnessEngine.Worker() {
            @Override public void execute(Runnable r) { tasks.add(r); }
            @Override public Object schedule(Runnable r, long delayMs) { scheduled.add(r); return r; }
            @Override public void cancel(Object handle) { scheduled.remove(handle); }
        };
        FakeMain main = new FakeMain();
        FakeSink sink = new FakeSink();
        sink.canOv = true;

        // (a) Timer drained before load(hwPending=false) completes -> zero 255 write, IDLE status.
        FakePrefs prefsA = new FakePrefs();
        prefsA.percent = 100;
        prefsA.hwPending = false;
        FakeHw hwA = new FakeHw();
        hwA.capable = true;
        BrightnessEngine.Coordinator engA = new BrightnessEngine.Coordinator(
                () -> 1000L, prefsA, main, worker, hwA, sink);
        engA.start();
        engA.bindServer(new Object(), true);
        Runnable loadA = tasks.remove(0);
        Runnable probeA = tasks.remove(0);
        engA.setHomeVisible(true);

        assertTrue(engA.setPercent(50, false).isOk());
        probeA.run();
        assertTrue(engA.isHwWritePendingRecovery());
        assertTrue(engA.setPercent(100, false).isOk());
        assertFalse("Unloaded unowned 100% must not schedule a racing 255 timer", engA.hasQueuedHwWrite());
        assertTrue(scheduled.isEmpty());
        assertTrue(engA.isHwWritePendingRecovery());
        assertEquals(BrightnessPolicy.Hardware.IDLE, engA.snapshot().hardware);

        List<Runnable> copy = new ArrayList<>(scheduled);
        scheduled.clear();
        for (Runnable r : copy) r.run();
        while (!tasks.isEmpty()) tasks.remove(0).run();
        assertTrue(hwA.calls.isEmpty());

        loadA.run();
        while (!tasks.isEmpty()) tasks.remove(0).run();
        assertTrue(engA.isPrefsLoaded());
        assertFalse(engA.isHwWritePendingRecovery());
        assertFalse(engA.hasQueuedHwWrite());
        assertTrue(scheduled.isEmpty());
        assertTrue(hwA.calls.isEmpty());
        BrightnessPolicy.Hardware statusA = engA.snapshot().hardware;
        assertEquals(BrightnessPolicy.Hardware.IDLE, statusA);

        // (b) Load(hwPending=false) completes before timer drain -> identical zero write and status.
        tasks.clear();
        scheduled.clear();
        FakePrefs prefsB = new FakePrefs();
        prefsB.percent = 100;
        prefsB.hwPending = false;
        FakeHw hwB = new FakeHw();
        hwB.capable = true;
        BrightnessEngine.Coordinator engB = new BrightnessEngine.Coordinator(
                () -> 1000L, prefsB, main, worker, hwB, sink);
        engB.start();
        engB.bindServer(new Object(), true);
        Runnable loadB = tasks.remove(0);
        Runnable probeB = tasks.remove(0);
        engB.setHomeVisible(true);

        assertTrue(engB.setPercent(50, false).isOk());
        probeB.run();
        assertTrue(engB.isHwWritePendingRecovery());
        assertTrue(engB.setPercent(100, false).isOk());
        assertFalse(engB.hasQueuedHwWrite());
        assertTrue(scheduled.isEmpty());
        assertTrue(engB.isHwWritePendingRecovery());

        loadB.run();
        while (!tasks.isEmpty()) tasks.remove(0).run();
        assertTrue(engB.isPrefsLoaded());
        assertFalse(engB.isHwWritePendingRecovery());
        assertFalse(engB.hasQueuedHwWrite());
        assertTrue(scheduled.isEmpty());

        copy = new ArrayList<>(scheduled);
        scheduled.clear();
        for (Runnable r : copy) r.run();
        while (!tasks.isEmpty()) tasks.remove(0).run();
        assertTrue(hwB.calls.isEmpty());
        assertEquals(statusA, engB.snapshot().hardware);

        // (c) Stale un-dispatched 50% timer is cancelled when 100% arrives before load without stranding PENDING.
        tasks.clear();
        scheduled.clear();
        FakePrefs prefsStale = new FakePrefs();
        prefsStale.percent = 100;
        prefsStale.hwPending = false;
        FakeHw hwStale = new FakeHw();
        hwStale.capable = true;
        BrightnessEngine.Coordinator engStale = new BrightnessEngine.Coordinator(
                () -> 1000L, prefsStale, main, worker, hwStale, sink);
        engStale.start();
        engStale.bindServer(new Object(), true);
        Runnable loadStale = tasks.remove(0);
        Runnable probeStale = tasks.remove(0);
        engStale.setHomeVisible(true);

        probeStale.run();
        assertTrue(engStale.setPercent(50, false).isOk());
        assertTrue(engStale.hasQueuedHwWrite());
        assertEquals(1, scheduled.size());
        assertEquals(BrightnessPolicy.Hardware.PENDING, engStale.snapshot().hardware);

        assertTrue(engStale.setPercent(100, false).isOk());
        assertFalse("Stale 50% write must be cancelled on unloaded 100%", engStale.hasQueuedHwWrite());
        assertTrue(scheduled.isEmpty());
        assertTrue(engStale.isHwWritePendingRecovery());
        assertEquals(BrightnessPolicy.Hardware.IDLE, engStale.snapshot().hardware);

        loadStale.run();
        while (!tasks.isEmpty()) tasks.remove(0).run();
        assertFalse(engStale.isHwWritePendingRecovery());
        assertFalse(engStale.hasQueuedHwWrite());
        assertTrue(scheduled.isEmpty());
        assertTrue(hwStale.calls.isEmpty());
        assertEquals(statusA, engStale.snapshot().hardware);

        // (d) Already in-flight 50% write when 100% arrives still resolves back to 255 cleanly.
        tasks.clear();
        scheduled.clear();
        FakePrefs prefsFlight = new FakePrefs();
        prefsFlight.percent = 100;
        prefsFlight.hwPending = false;
        FakeHw hwFlight = new FakeHw();
        hwFlight.capable = true;
        int expected50 = BrightnessPolicy.percentToByte(50);
        hwFlight.nextSet = new TvdClient.Result(true, true, 200,
                "{\"ok\":true,\"value\":" + expected50 + ",\"systemValue\":" + expected50 + ",\"mode\":0}");
        BrightnessEngine.Coordinator engFlight = new BrightnessEngine.Coordinator(
                () -> 1000L, prefsFlight, main, worker, hwFlight, sink);
        engFlight.start();
        engFlight.bindServer(new Object(), true);
        while (!tasks.isEmpty()) tasks.remove(0).run();
        engFlight.setHomeVisible(true);

        assertTrue(engFlight.setPercent(50, false).isOk());
        while (!tasks.isEmpty()) tasks.remove(0).run(); // drain persistAsync so only hw write queues next
        copy = new ArrayList<>(scheduled);
        scheduled.clear();
        for (Runnable r : copy) r.run();
        assertEquals("50% write must now be in flight on worker", 1, tasks.size());

        assertTrue(engFlight.setPercent(100, false).isOk());
        assertTrue("100% arriving during in-flight 50% must queue 255 recovery",
                engFlight.hasQueuedHwWrite());
        assertEquals(BrightnessPolicy.Hardware.PENDING, engFlight.snapshot().hardware);

        // Finish in-flight 50% -> immediately pumps queued 255.
        tasks.remove(0).run();
        hwFlight.nextSet = new TvdClient.Result(true, true, 200,
                "{\"ok\":true,\"value\":255,\"systemValue\":255,\"mode\":0}");
        while (!tasks.isEmpty()) tasks.remove(0).run();
        copy = new ArrayList<>(scheduled);
        scheduled.clear();
        for (Runnable r : copy) r.run();
        while (!tasks.isEmpty()) tasks.remove(0).run();
        assertEquals(List.of("set:" + expected50, "set:255"), hwFlight.calls);
        assertFalse(engFlight.isHwWritePendingRecovery());
        assertEquals(BrightnessPolicy.Hardware.WRITTEN, engFlight.snapshot().hardware);
    }

    @Test public void pendingResetStillBeatsExplicit100OnInitialLoad() {
        List<Runnable> tasks = new ArrayList<>();
        List<Runnable> scheduled = new ArrayList<>();
        BrightnessEngine.Worker worker = new BrightnessEngine.Worker() {
            @Override public void execute(Runnable r) { tasks.add(r); }
            @Override public Object schedule(Runnable r, long delayMs) { scheduled.add(r); return r; }
            @Override public void cancel(Object handle) { scheduled.remove(handle); }
        };
        FakePrefs prefs = new FakePrefs();
        prefs.percent = 50;
        prefs.hwPending = true;
        FakeMain main = new FakeMain();
        FakeHw hw = new FakeHw();
        hw.capable = true;
        FakeSink sink = new FakeSink();
        sink.canOv = true;
        BrightnessEngine.Coordinator eng = new BrightnessEngine.Coordinator(
                () -> 1000L, prefs, main, worker, hw, sink);
        eng.start();
        eng.bindServer(new Object(), true);
        Runnable loadTask = tasks.remove(0);
        Runnable probeTask = tasks.remove(0);
        eng.setHomeVisible(true);

        assertTrue(eng.setPercent(50, false).isOk());
        assertTrue(eng.setPercent(100, false).isOk());
        assertTrue(eng.isHwWritePendingRecovery());
        assertTrue(eng.reset(false).isOk());
        assertTrue(eng.isPendingHwReset());
        probeTask.run();
        loadTask.run();
        while (!tasks.isEmpty()) tasks.remove(0).run();
        List<Runnable> copy = new ArrayList<>(scheduled);
        scheduled.clear();
        for (Runnable r : copy) r.run();
        while (!tasks.isEmpty()) tasks.remove(0).run();
        assertEquals("pendingHwReset must stay strictly higher priority than explicit 100% recovery",
                List.of("reset"), hw.calls);
        assertFalse(eng.isPendingHwReset());
        assertFalse(eng.isHwWritePendingRecovery());
        assertFalse(prefs.hwPending);
    }
}
