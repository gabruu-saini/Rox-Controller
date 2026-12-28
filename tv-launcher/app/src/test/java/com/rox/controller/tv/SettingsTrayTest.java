package com.rox.controller.tv;

import org.junit.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;

import static org.junit.Assert.*;

public class SettingsTrayTest {
    private static void assertOpacitySafe(String step, int dimAlpha, int scrimAlpha) {
        assertTrue(step + " additive exceeded 191: dim=" + dimAlpha + " scrim=" + scrimAlpha,
                dimAlpha + scrimAlpha <= BrightnessPolicy.MAX_DIM_ALPHA);
        assertTrue(step + " SrcOver exceeded 191: dim=" + dimAlpha + " scrim=" + scrimAlpha,
                BrightnessPolicy.combinedBlackAlpha(dimAlpha, scrimAlpha) <= BrightnessPolicy.MAX_DIM_ALPHA);
    }

    @Test
    public void h1SynchronousOrderingOnQuickAndAppearancePagesStaysWithin191() {
        for (boolean appearancePage : new boolean[]{false, true}) {
            int[] currentDim = {0};
            int[] currentScrim = {BrightnessPolicy.TRAY_SCRIM_ALPHA};
            int[] barUpdates = {0};
            List<String> events = new ArrayList<>();
            SettingsTray.ScrimLifecycle lifecycle = new SettingsTray.ScrimLifecycle();
            lifecycle.setAppearancePage(appearancePage);

            BrightnessEngine.SurfaceSink sink = new BrightnessEngine.SurfaceSink() {
                @Override public boolean canOverlay() { return true; }
                @Override public float maxObscuringOpacity() { return 1f; }
                @Override public boolean hasHomeSink() { return true; }
                @Override public boolean applyOverlay(int a) {
                    currentDim[0] = a;
                    events.add("dim:" + a);
                    assertOpacitySafe("applyOverlay", currentDim[0], currentScrim[0]);
                    return true;
                }
                @Override public boolean applyLauncher(int a) {
                    currentDim[0] = a;
                    events.add("dim:" + a);
                    assertOpacitySafe("applyLauncher", currentDim[0], currentScrim[0]);
                    return true;
                }
                @Override public void clearAll() {
                    currentDim[0] = 0;
                    events.add("dim:0");
                    assertOpacitySafe("clearAll", currentDim[0], currentScrim[0]);
                }
            };
            BrightnessEngine.Prefs prefs = new BrightnessEngine.Prefs() {
                @Override public int loadPercent() { return 100; }
                @Override public boolean loadHwPending() { return false; }
                @Override public boolean loadGrantAttempted() { return false; }
                @Override public boolean loadEverGranted() { return false; }
                @Override public boolean save(int p, boolean hw, boolean att, boolean gr) { return true; }
            };
            BrightnessEngine.MainExecutor main = new BrightnessEngine.MainExecutor() {
                @Override public boolean isMain() { return true; }
                @Override public void post(Runnable r) { r.run(); }
                @Override public boolean runSync(Runnable r, long timeoutMs) { r.run(); return true; }
            };
            Queue<Runnable> workerQ = new ArrayDeque<>();
            BrightnessEngine.Worker worker = new BrightnessEngine.Worker() {
                @Override public void execute(Runnable r) { workerQ.add(r); }
                @Override public Object schedule(Runnable r, long delayMs) { return r; }
                @Override public void cancel(Object handle) {}
            };
            BrightnessEngine.HardwarePort hw = new BrightnessEngine.HardwarePort() {
                @Override public boolean isCapableCached() { return false; }
                @Override public boolean probeCapable() { return false; }
                @Override public TvdClient.Result setValue(int v) { return TvdClient.Result.unhandled(); }
                @Override public TvdClient.Result reset() { return TvdClient.Result.unhandled(); }
                @Override public TvdClient.Result grantOverlay() { return TvdClient.Result.unhandled(); }
            };
            BrightnessEngine.Coordinator eng = new BrightnessEngine.Coordinator(
                    () -> 1000L, prefs, main, worker, hw, sink);
            BrightnessEngine.Listener listener = new BrightnessEngine.Listener() {
                @Override public void onBeforeSnapshot(BrightnessPolicy.Snapshot upcoming) {
                    lifecycle.applyBrightness(upcoming, true, a -> {
                        currentScrim[0] = a;
                        events.add("scrim:" + a);
                        assertOpacitySafe("before", currentDim[0], currentScrim[0]);
                    }, s -> barUpdates[0]++);
                }
                @Override public void onSnapshot(BrightnessPolicy.Snapshot snap) {
                    lifecycle.applyBrightness(snap, false, a -> {
                        currentScrim[0] = a;
                        events.add("scrim:" + a);
                        assertOpacitySafe("after", currentDim[0], currentScrim[0]);
                    }, s -> barUpdates[0]++);
                }
            };
            eng.bindServer(new Object(), false);
            eng.setHomeVisible(true);
            lifecycle.beginOpen(() -> eng.addListener(listener));
            eng.setTrayOpen(true);

            events.clear();
            // Increase dim: 0 -> 191 must attenuate scrim to 0 BEFORE applying dim 191.
            eng.setPercent(0, true);
            assertEquals(0, currentScrim[0]);
            assertEquals(191, currentDim[0]);
            int scrimIdx = events.indexOf("scrim:0");
            int dimIdx = events.indexOf("dim:191");
            assertTrue("scrim must attenuate before dim increases: " + events, scrimIdx >= 0 && dimIdx > scrimIdx);

            // Decrease dim: 191 -> 0 must clear dimmer BEFORE raising scrim back to 87.
            events.clear();
            eng.setPercent(100, true);
            assertEquals(0, currentDim[0]);
            assertEquals(0x57, currentScrim[0]);
            int clearIdx = events.indexOf("dim:0");
            int raiseIdx = events.indexOf("scrim:87");
            assertTrue("dim must drop before scrim rises: " + events, clearIdx >= 0 && raiseIdx > clearIdx);

            if (appearancePage) {
                // Only initial addListener ran before we switched? No, appearance was set before open.
                assertEquals(0, barUpdates[0]);
            } else {
                assertTrue(barUpdates[0] > 0);
            }
        }
    }

    @Test
    public void h1ListenerRetainedThroughCloseFadeAndIdempotentAgainstDoubleClose() {
        int[] attaches = {0};
        int[] detaches = {0};
        int[] scrim = {BrightnessPolicy.TRAY_SCRIM_ALPHA};
        SettingsTray.ScrimLifecycle lifecycle = new SettingsTray.ScrimLifecycle();

        lifecycle.beginOpen(() -> attaches[0]++);
        assertEquals(1, attaches[0]);
        assertTrue(lifecycle.isListenerAttached());

        // Start close fade -> listener MUST stay attached during the 200 ms fade.
        int gen1 = lifecycle.beginClose();
        assertTrue(gen1 > 0);
        assertTrue(lifecycle.isClosingFade());
        assertTrue(lifecycle.isListenerAttached());
        assertEquals(0, detaches[0]);

        // Double close is idempotent and does not detach or bump fade gen.
        assertEquals(-1, lifecycle.beginClose());
        assertTrue(lifecycle.isListenerAttached());
        assertEquals(0, detaches[0]);

        // Mid-fade brightness update still updates scrim synchronously.
        BrightnessPolicy.Snapshot dimSnap = new BrightnessPolicy.Snapshot(
                0, BrightnessPolicy.Scope.LAUNCHER, BrightnessPolicy.Hardware.UNAVAILABLE, null, 2, 191);
        assertTrue(lifecycle.applyBrightness(dimSnap, true, a -> scrim[0] = a, null));
        assertEquals(0, scrim[0]);

        // Reopen mid-fade cancels old fade generation without detaching or double-attaching.
        lifecycle.beginOpen(() -> attaches[0]++);
        assertEquals(1, attaches[0]);
        assertFalse(lifecycle.finishCloseFade(gen1, () -> detaches[0]++));
        assertTrue(lifecycle.isListenerAttached());
        assertEquals(0, detaches[0]);

        // Second close completes cleanly and detaches exactly once.
        int gen2 = lifecycle.beginClose();
        assertTrue(gen2 > gen1);
        assertTrue(lifecycle.finishCloseFade(gen2, () -> detaches[0]++));
        assertFalse(lifecycle.isListenerAttached());
        assertEquals(1, detaches[0]);
        assertFalse(lifecycle.finishCloseFade(gen2, () -> detaches[0]++));
        assertEquals(1, detaches[0]);
    }
}
