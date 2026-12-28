package com.rox.controller.tv;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.widget.FrameLayout;

import org.json.JSONObject;

import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Single application-scoped authority for TV brightness level, software dim surface, optional
 * hardware write via {@code tvd}, persistence, coalescing, and blocker coordination.
 */
final class BrightnessEngine implements BrightnessPolicy.Port {
    static final long COALESCE_MS = 180L;
    static final long MAIN_WAIT_MS = 500L;
    static final long LOCAL_RESET_PRIORITY_MS = 5_000L;

    enum Blocker { STATUS, PAIRING }

    interface Clock {
        long nowMs();
    }

    interface Prefs {
        int loadPercent();
        boolean loadHwPending();
        boolean loadGrantAttempted();
        boolean loadEverGranted();
        boolean save(int percent, boolean hwPending, boolean grantAttempted, boolean everGranted);
    }

    interface MainExecutor {
        boolean isMain();
        void post(Runnable r);
        boolean runSync(Runnable r, long timeoutMs);
    }

    interface Worker {
        void execute(Runnable r);
        Object schedule(Runnable r, long delayMs);
        void cancel(Object handle);
    }

    interface HardwarePort {
        boolean isCapable();
        TvdClient.Result setValue(int valueByte);
        TvdClient.Result reset();
        TvdClient.Result grantOverlay();
    }

    interface SurfaceSink {
        boolean canOverlay();
        float maxObscuringOpacity();
        boolean hasHomeSink();
        boolean applyOverlay(int hybridAlpha);
        boolean applyLauncher(int alpha);
        void clearAll();
    }

    interface Listener {
        void onSnapshot(BrightnessPolicy.Snapshot snap);
    }

    /** Pure-Java coordinator testable on the host JVM with zero Android SDK dependencies. */
    static final class Coordinator implements BrightnessPolicy.Port {
        private final Clock clock;
        private final Prefs prefs;
        private final MainExecutor main;
        private final Worker worker;
        private final HardwarePort hw;
        private final SurfaceSink sink;
        private final CopyOnWriteArraySet<Listener> listeners = new CopyOnWriteArraySet<>();

        // Main-thread state
        private int percent = 100;
        private boolean hwMayBeAdjusted;
        private boolean grantAttempted;
        private boolean everGranted;
        private boolean readinessKnown;
        private boolean hybridReady;
        private boolean serviceBound;
        private boolean trayOpen;
        private boolean statusBlocked;
        private boolean pairingBlocked;
        private boolean homeVisible;
        private boolean initLoaded;
        private boolean userActed;
        private boolean storageFailed;
        private boolean grantInFlight;
        private long serviceEpoch;
        private long commandGen;
        private long revision = 1L;
        private long localResetPriorityUntilMs;
        private BrightnessPolicy.Hardware hwStatus = BrightnessPolicy.Hardware.UNAVAILABLE;
        private Integer systemValue;
        private BrightnessPolicy.Scope scope = BrightnessPolicy.Scope.OFF;
        private int dimAlpha;
        private Object scheduledHw;
        private boolean hwOpInFlight;
        private Integer queuedHwValue;
        private boolean queuedHwReset;
        private long queuedHwEpoch;
        private long queuedHwGen;
        private volatile BrightnessPolicy.Snapshot cachedSnapshot;
        private Object serverToken;

        Coordinator(Clock clock, Prefs prefs, MainExecutor main, Worker worker,
                    HardwarePort hw, SurfaceSink sink) {
            this.clock = clock;
            this.prefs = prefs;
            this.main = main;
            this.worker = worker;
            this.hw = hw;
            this.sink = sink;
            this.cachedSnapshot = BrightnessPolicy.Snapshot.clear(hwStatus, revision);
        }

        void start() {
            worker.execute(() -> {
                int savedP = prefs.loadPercent();
                boolean savedHw = prefs.loadHwPending();
                boolean savedAttempt = prefs.loadGrantAttempted();
                boolean savedGranted = prefs.loadEverGranted();
                main.post(() -> {
                    if (initLoaded) return;
                    initLoaded = true;
                    grantAttempted = savedAttempt;
                    everGranted = savedGranted;
                    if (!userActed) {
                        percent = BrightnessPolicy.clampPercent(savedP);
                        hwMayBeAdjusted = savedHw;
                        if (savedHw) {
                            hwStatus = BrightnessPolicy.Hardware.UNCERTAIN;
                        }
                        if (readinessKnown) {
                            reconcileOnMain(false);
                        } else {
                            publishOnMain();
                        }
                    } else {
                        publishOnMain();
                    }
                });
            });
        }

        void addListener(Listener l) {
            if (l == null) return;
            listeners.add(l);
            l.onSnapshot(cachedSnapshot);
        }

        void removeListener(Listener l) {
            if (l != null) listeners.remove(l);
        }

        void bindServer(Object token, boolean hybrid) {
            runOnMainNow(() -> {
                serverToken = token;
                serviceBound = true;
                readinessKnown = true;
                hybridReady = hybrid;
                serviceEpoch++;
                if (sink.canOverlay()) everGranted = true;
                refreshHwIdleStatus();
                reconcileOnMain(false);
            });
        }

        void clearServer(Object token) {
            runOnMainNow(() -> {
                if (serverToken != token) return;
                serverToken = null;
                serviceBound = false;
                hybridReady = false;
                serviceEpoch++;
                cancelScheduledHw();
                queuedHwValue = null;
                queuedHwReset = false;
                sink.clearAll();
                scope = percent < 100 ? BrightnessPolicy.Scope.DEFERRED : BrightnessPolicy.Scope.OFF;
                dimAlpha = percent < 100 ? BrightnessPolicy.hybridAlpha(BrightnessPolicy.percentToByte(percent)) : 0;
                refreshHwIdleStatus();
                revision++;
                publishOnMain();
            });
        }

        void onServiceDestroyed() {
            runOnMainNow(() -> {
                serverToken = null;
                serviceBound = false;
                hybridReady = false;
                serviceEpoch++;
                commandGen++;
                cancelScheduledHw();
                queuedHwValue = null;
                queuedHwReset = false;
                sink.clearAll();
                scope = percent < 100 ? BrightnessPolicy.Scope.DEFERRED : BrightnessPolicy.Scope.OFF;
                dimAlpha = percent < 100 ? BrightnessPolicy.hybridAlpha(BrightnessPolicy.percentToByte(percent)) : 0;
                refreshHwIdleStatus();
                revision++;
                publishOnMain();
            });
        }

        void setHomeVisible(boolean visible) {
            runOnMainNow(() -> {
                homeVisible = visible;
                reconcileOnMain(false);
            });
        }

        void setTrayOpen(boolean open) {
            runOnMainNow(() -> {
                if (trayOpen == open) return;
                trayOpen = open;
                reconcileOnMain(false);
            });
        }

        void setBlocker(Blocker blocker, boolean active) {
            runOnMainNow(() -> {
                if (blocker == Blocker.STATUS) {
                    if (statusBlocked == active) return;
                    statusBlocked = active;
                } else {
                    if (pairingBlocked == active) return;
                    pairingBlocked = active;
                }
                reconcileOnMain(false);
            });
        }

        void onPermissionChanged() {
            runOnMainNow(() -> {
                if (sink.canOverlay()) {
                    everGranted = true;
                    persistAsync(percent, hwMayBeAdjusted, grantAttempted, true);
                }
                reconcileOnMain(false);
            });
        }

        void onScreenChanged() {
            runOnMainNow(() -> reconcileOnMain(false));
        }

        boolean canOfferOverlayGrant() {
            BrightnessPolicy.Snapshot s = cachedSnapshot;
            return s.percent == 100 && serviceBound && hybridReady && hw.isCapable()
                    && !sink.canOverlay() && !everGranted && !grantAttempted && !grantInFlight;
        }

        boolean hasOverlayPermission() {
            return sink.canOverlay();
        }

        boolean wasOverlayGrantAttempted() {
            return grantAttempted;
        }

        boolean isStorageFailed() {
            return storageFailed;
        }

        void requestOverlayGrant() {
            runOnMainNow(() -> {
                if (!serviceBound || !hybridReady || !hw.isCapable()) return;
                if (sink.canOverlay()) {
                    everGranted = true;
                    persistAsync(percent, hwMayBeAdjusted, grantAttempted, true);
                    reconcileOnMain(false);
                    return;
                }
                if (grantAttempted || everGranted || grantInFlight) return;
                grantAttempted = true;
                grantInFlight = true;
                long epoch = serviceEpoch;
                boolean saved = false;
                persistAsync(percent, hwMayBeAdjusted, true, everGranted);
                publishOnMain();
                worker.execute(() -> {
                    TvdClient.Result res = hw.grantOverlay();
                    boolean grantedNow = res != null && res.ok && sink.canOverlay();
                    main.post(() -> {
                        grantInFlight = false;
                        if (grantedNow) everGranted = true;
                        persistAsync(percent, hwMayBeAdjusted, grantAttempted, everGranted);
                        if (epoch == serviceEpoch) {
                            reconcileOnMain(true);
                        } else {
                            publishOnMain();
                        }
                    });
                });
                if (saved) publishOnMain();
            });
        }

        @Override
        public BrightnessPolicy.Snapshot snapshot() {
            return cachedSnapshot;
        }

        @Override
        public BrightnessPolicy.Result setPercent(int rawPercent, boolean fromRemote) {
            int p = BrightnessPolicy.clampPercent(rawPercent);
            BrightnessPolicy.Result[] out = new BrightnessPolicy.Result[1];
            boolean completed = main.runSync(() -> out[0] = applySetOnMain(p, fromRemote), MAIN_WAIT_MS);
            if (!completed || out[0] == null) {
                return BrightnessPolicy.Result.err(503, "unavailable", cachedSnapshot);
            }
            return out[0];
        }

        @Override
        public BrightnessPolicy.Result reset(boolean fromRemote) {
            BrightnessPolicy.Result[] out = new BrightnessPolicy.Result[1];
            boolean completed = main.runSync(() -> out[0] = applyResetOnMain(fromRemote), MAIN_WAIT_MS);
            if (!completed || out[0] == null) {
                return BrightnessPolicy.Result.err(503, "unavailable", cachedSnapshot);
            }
            return out[0];
        }

        private BrightnessPolicy.Result applySetOnMain(int p, boolean fromRemote) {
            long now = clock.nowMs();
            if (fromRemote && now < localResetPriorityUntilMs) {
                return BrightnessPolicy.Result.err(409, "local_reset", cachedSnapshot);
            }
            userActed = true;
            percent = p;
            commandGen++;
            long gen = commandGen;
            long epoch = serviceEpoch;
            boolean eligible = hybridReady && serviceBound && hw.isCapable();
            boolean useHybrid = useHybridProfile(eligible);
            if (p == 100) {
                systemValue = null;
                if (eligible || hwMayBeAdjusted) {
                    hwStatus = BrightnessPolicy.Hardware.PENDING;
                    scheduleHwWrite(255, epoch, gen);
                } else {
                    cancelScheduledHw();
                    queuedHwValue = null;
                    queuedHwReset = false;
                    hwStatus = BrightnessPolicy.Hardware.UNAVAILABLE;
                }
            } else {
                if (eligible) {
                    hwStatus = BrightnessPolicy.Hardware.PENDING;
                    systemValue = null;
                    scheduleHwWrite(BrightnessPolicy.percentToByte(p), epoch, gen);
                } else if (!useHybrid) {
                    hwStatus = BrightnessPolicy.Hardware.UNAVAILABLE;
                    systemValue = null;
                }
            }
            reconcileOnMain(true);
            persistAsync(percent, hwMayBeAdjusted, grantAttempted, everGranted);
            return BrightnessPolicy.Result.ok(cachedSnapshot);
        }

        private BrightnessPolicy.Result applyResetOnMain(boolean fromRemote) {
            userActed = true;
            if (!fromRemote) {
                localResetPriorityUntilMs = clock.nowMs() + LOCAL_RESET_PRIORITY_MS;
            }
            percent = 100;
            commandGen++;
            long gen = commandGen;
            long epoch = serviceEpoch;
            cancelScheduledHw();
            queuedHwValue = null;
            systemValue = null;
            sink.clearAll();
            boolean needRelease = hwMayBeAdjusted
                    || hwStatus == BrightnessPolicy.Hardware.WRITTEN
                    || hwStatus == BrightnessPolicy.Hardware.PENDING
                    || hwStatus == BrightnessPolicy.Hardware.UNCERTAIN;
            if (needRelease && serviceBound && hybridReady && hw.isCapable()) {
                hwStatus = BrightnessPolicy.Hardware.PENDING;
                scheduleHwReset(epoch, gen);
            } else if (!needRelease) {
                refreshHwIdleStatus();
            } else {
                hwStatus = BrightnessPolicy.Hardware.UNCERTAIN;
            }
            reconcileOnMain(true);
            persistAsync(100, hwMayBeAdjusted, grantAttempted, everGranted);
            return BrightnessPolicy.Result.ok(cachedSnapshot);
        }

        private boolean useHybridProfile(boolean hwEligible) {
            return hwEligible || hwMayBeAdjusted
                    || hwStatus == BrightnessPolicy.Hardware.PENDING
                    || hwStatus == BrightnessPolicy.Hardware.WRITTEN
                    || hwStatus == BrightnessPolicy.Hardware.UNCERTAIN;
        }

        private void refreshHwIdleStatus() {
            if (hwMayBeAdjusted) {
                if (hwStatus != BrightnessPolicy.Hardware.WRITTEN && hwStatus != BrightnessPolicy.Hardware.PENDING) {
                    hwStatus = BrightnessPolicy.Hardware.UNCERTAIN;
                }
            } else if (serviceBound && hybridReady && hw.isCapable()) {
                if (hwStatus != BrightnessPolicy.Hardware.DENIED && hwStatus != BrightnessPolicy.Hardware.FAILED) {
                    hwStatus = BrightnessPolicy.Hardware.IDLE;
                }
            } else {
                hwStatus = BrightnessPolicy.Hardware.UNAVAILABLE;
            }
        }

        private void reconcileOnMain(boolean forceBump) {
            boolean eligible = hybridReady && serviceBound && hw.isCapable();
            boolean useHybrid = useHybridProfile(eligible);
            int v = BrightnessPolicy.percentToByte(percent);
            int targetAlpha = percent == 100 ? 0
                    : useHybrid ? BrightnessPolicy.hybridAlpha(v) : BrightnessPolicy.launcherAlpha(percent);

            BrightnessPolicy.Scope nextScope;
            int effectiveAlpha = targetAlpha;
            if (percent == 100 || targetAlpha <= 0) {
                sink.clearAll();
                nextScope = BrightnessPolicy.Scope.OFF;
                effectiveAlpha = 0;
            } else if (statusBlocked || pairingBlocked) {
                sink.clearAll();
                nextScope = BrightnessPolicy.Scope.DEFERRED;
            } else if (trayOpen) {
                // While Quick settings is open, use local preview below tray controls so controls stay crisp.
                if (homeVisible && sink.hasHomeSink() && sink.applyLauncher(targetAlpha)) {
                    nextScope = BrightnessPolicy.Scope.LAUNCHER;
                } else {
                    sink.clearAll();
                    nextScope = BrightnessPolicy.Scope.DEFERRED;
                }
            } else if (serviceBound && sink.canOverlay()) {
                // Overlay scope always uses the hybrid profile (<= 127).
                int ovTarget = BrightnessPolicy.capForObscuringOpacity(
                        BrightnessPolicy.hybridAlpha(v), sink.maxObscuringOpacity());
                if (sink.applyOverlay(ovTarget)) {
                    nextScope = BrightnessPolicy.Scope.OVERLAY;
                    effectiveAlpha = ovTarget;
                } else if (homeVisible && sink.hasHomeSink() && sink.applyLauncher(targetAlpha)) {
                    nextScope = BrightnessPolicy.Scope.LAUNCHER;
                } else {
                    sink.clearAll();
                    nextScope = BrightnessPolicy.Scope.DEFERRED;
                }
            } else if (homeVisible && sink.hasHomeSink() && sink.applyLauncher(targetAlpha)) {
                nextScope = BrightnessPolicy.Scope.LAUNCHER;
            } else {
                sink.clearAll();
                nextScope = BrightnessPolicy.Scope.DEFERRED;
            }

            boolean changed = forceBump || nextScope != scope || effectiveAlpha != dimAlpha
                    || cachedSnapshot.percent != percent || cachedSnapshot.hardware != hwStatus
                    || !java.util.Objects.equals(cachedSnapshot.systemValue, systemValue);
            scope = nextScope;
            dimAlpha = effectiveAlpha;
            if (changed) {
                revision++;
                publishOnMain();
            }
        }

        private void publishOnMain() {
            BrightnessPolicy.Snapshot snap = new BrightnessPolicy.Snapshot(
                    percent, scope, hwStatus, systemValue, revision, dimAlpha);
            cachedSnapshot = snap;
            for (Listener l : listeners) {
                try { l.onSnapshot(snap); } catch (Throwable ignored) {}
            }
        }

        private void persistAsync(int p, boolean hwPending, boolean attempted, boolean granted) {
            worker.execute(() -> {
                boolean ok = prefs.save(p, hwPending, attempted, granted);
                if (!ok) {
                    main.post(() -> storageFailed = true);
                }
            });
        }

        private void cancelScheduledHw() {
            if (scheduledHw != null) {
                worker.cancel(scheduledHw);
                scheduledHw = null;
            }
        }

        private void scheduleHwWrite(int valueByte, long epoch, long gen) {
            cancelScheduledHw();
            queuedHwValue = valueByte;
            queuedHwReset = false;
            queuedHwEpoch = epoch;
            queuedHwGen = gen;
            scheduledHw = worker.schedule(() -> main.post(() -> {
                scheduledHw = null;
                pumpHwOnMain();
            }), COALESCE_MS);
        }

        private void scheduleHwReset(long epoch, long gen) {
            cancelScheduledHw();
            queuedHwReset = true;
            queuedHwValue = null;
            queuedHwEpoch = epoch;
            queuedHwGen = gen;
            pumpHwOnMain();
        }

        private void pumpHwOnMain() {
            if (hwOpInFlight) return;
            if (!serviceBound || !hybridReady || !hw.isCapable()) {
                queuedHwValue = null;
                queuedHwReset = false;
                return;
            }
            if (queuedHwReset) {
                final long epoch = queuedHwEpoch;
                final long gen = queuedHwGen;
                queuedHwReset = false;
                hwOpInFlight = true;
                worker.execute(() -> {
                    TvdClient.Result res = hw.reset();
                    main.post(() -> {
                        hwOpInFlight = false;
                        if (epoch == serviceEpoch && gen == commandGen) {
                            if (res != null && res.ok) {
                                hwMayBeAdjusted = false;
                                systemValue = null;
                                hwStatus = hw.isCapable() ? BrightnessPolicy.Hardware.IDLE
                                        : BrightnessPolicy.Hardware.UNAVAILABLE;
                                persistAsync(percent, false, grantAttempted, everGranted);
                            } else if (res != null && res.code == 403) {
                                hwStatus = BrightnessPolicy.Hardware.DENIED;
                            } else {
                                hwStatus = BrightnessPolicy.Hardware.UNCERTAIN;
                            }
                            reconcileOnMain(true);
                        }
                        if (queuedHwReset || queuedHwValue != null) pumpHwOnMain();
                    });
                });
                return;
            }
            if (queuedHwValue != null) {
                final int targetByte = queuedHwValue;
                final long epoch = queuedHwEpoch;
                final long gen = queuedHwGen;
                queuedHwValue = null;
                // Skip duplicate write if already verified at the exact same floor target.
                int targetH = BrightnessPolicy.hardwareLevel(targetByte);
                if (hwStatus == BrightnessPolicy.Hardware.WRITTEN
                        && systemValue != null && systemValue == targetH) {
                    return;
                }
                hwOpInFlight = true;
                worker.execute(() -> {
                    // Persist pending hardware marker BEFORE first system write. Do not write if save fails.
                    if (!hwMayBeAdjusted) {
                        boolean marked = prefs.save(percent, true, grantAttempted, everGranted);
                        if (!marked) {
                            main.post(() -> {
                                hwOpInFlight = false;
                                storageFailed = true;
                                if (epoch == serviceEpoch && gen == commandGen) {
                                    hwStatus = BrightnessPolicy.Hardware.FAILED;
                                    reconcileOnMain(true);
                                }
                                if (queuedHwReset || queuedHwValue != null) pumpHwOnMain();
                            });
                            return;
                        }
                    }
                    TvdClient.Result res = hw.setValue(targetByte);
                    main.post(() -> {
                        hwOpInFlight = false;
                        if (epoch != serviceEpoch) {
                            if (queuedHwReset || queuedHwValue != null) pumpHwOnMain();
                            return;
                        }
                        if (res != null && res.ok) {
                            hwMayBeAdjusted = true;
                            if (gen == commandGen) {
                                Integer parsedSys = parseVerifiedSystemValue(targetByte, res.body);
                                if (parsedSys != null) {
                                    hwStatus = BrightnessPolicy.Hardware.WRITTEN;
                                    systemValue = parsedSys;
                                } else {
                                    hwStatus = BrightnessPolicy.Hardware.UNCERTAIN;
                                    systemValue = null;
                                }
                            }
                        } else if (gen == commandGen) {
                            systemValue = null;
                            if (res != null && res.uncertain) {
                                hwMayBeAdjusted = true;
                                hwStatus = BrightnessPolicy.Hardware.UNCERTAIN;
                            } else if (res != null && res.code == 403) {
                                hwStatus = BrightnessPolicy.Hardware.DENIED;
                            } else if (res != null && res.code == 503) {
                                hwStatus = BrightnessPolicy.Hardware.UNAVAILABLE;
                            } else {
                                hwStatus = BrightnessPolicy.Hardware.FAILED;
                            }
                        }
                        reconcileOnMain(true);
                        if (queuedHwReset || queuedHwValue != null) pumpHwOnMain();
                    });
                });
            }
        }

        private static Integer parseVerifiedSystemValue(int sentByte, String body) {
            try {
                JSONObject o = new JSONObject(body);
                if (!Boolean.TRUE.equals(o.opt("ok"))) return null;
                Object valObj = o.opt("value");
                Object sysObj = o.opt("systemValue");
                Object modeObj = o.opt("mode");
                if (!(valObj instanceof Integer || valObj instanceof Long)) return null;
                if (!(sysObj instanceof Integer || sysObj instanceof Long)) return null;
                if (!(modeObj instanceof Integer || modeObj instanceof Long)) return null;
                int v = ((Number) valObj).intValue();
                int sys = ((Number) sysObj).intValue();
                int mode = ((Number) modeObj).intValue();
                if (v != sentByte) return null;
                return BrightnessPolicy.isValidHardwareResponse(sentByte, mode, sys) ? sys : null;
            } catch (Exception ignored) {
                return null;
            }
        }

        private void runOnMainNow(Runnable r) {
            if (main.isMain()) r.run();
            else main.post(r);
        }
    }

    // ---------------------------------------------------------------- Android singleton adapter

    private static volatile BrightnessEngine instance;

    static BrightnessEngine get(Context context) {
        BrightnessEngine existing = instance;
        if (existing != null) return existing;
        synchronized (BrightnessEngine.class) {
            if (instance == null) {
                instance = new BrightnessEngine(context.getApplicationContext());
            }
            return instance;
        }
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ScheduledExecutorService workerExec = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "rox-brightness");
        t.setDaemon(true);
        return t;
    });
    private final BrightnessDimmer dimmer;
    private final Coordinator coordinator;
    private volatile TvdClient tvdClient;

    private BrightnessEngine(Context appCtx) {
        SharedPreferences sp = appCtx.getSharedPreferences("brightness_v1", Context.MODE_PRIVATE);
        dimmer = new BrightnessDimmer(appCtx, new BrightnessDimmer.Observer() {
            @Override public void onPermissionChanged() { coordinator.onPermissionChanged(); }
            @Override public void onScreenChanged() { coordinator.onScreenChanged(); }
        });
        Prefs prefs = new Prefs() {
            @Override public int loadPercent() {
                try {
                    Object raw = sp.getAll().get("percent");
                    if (raw instanceof Integer i && i >= 0 && i <= 100) return i;
                } catch (Throwable ignored) {}
                return 100;
            }
            @Override public boolean loadHwPending() {
                try { return sp.getBoolean("hardwareMayBeAdjusted", false); } catch (Throwable ignored) { return false; }
            }
            @Override public boolean loadGrantAttempted() {
                try { return sp.getBoolean("overlayGrantAttempted", false); } catch (Throwable ignored) { return false; }
            }
            @Override public boolean loadEverGranted() {
                try { return sp.getBoolean("overlayEverGranted", false); } catch (Throwable ignored) { return false; }
            }
            @Override public boolean save(int percent, boolean hwPending, boolean attempted, boolean granted) {
                try {
                    return sp.edit()
                            .putInt("percent", BrightnessPolicy.clampPercent(percent))
                            .putBoolean("hardwareMayBeAdjusted", hwPending)
                            .putBoolean("overlayGrantAttempted", attempted)
                            .putBoolean("overlayEverGranted", granted)
                            .commit();
                } catch (Throwable ignored) {
                    return false;
                }
            }
        };
        MainExecutor main = new MainExecutor() {
            @Override public boolean isMain() {
                return Looper.myLooper() == Looper.getMainLooper();
            }
            @Override public void post(Runnable r) {
                mainHandler.post(r);
            }
            @Override public boolean runSync(Runnable r, long timeoutMs) {
                if (isMain()) {
                    r.run();
                    return true;
                }
                AtomicInteger state = new AtomicInteger(0); // 0=pending, 1=running, 2=done, -1=cancelled
                CountDownLatch latch = new CountDownLatch(1);
                mainHandler.post(() -> {
                    if (!state.compareAndSet(0, 1)) return;
                    try {
                        r.run();
                    } finally {
                        state.set(2);
                        latch.countDown();
                    }
                });
                try {
                    if (latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                        return state.get() == 2;
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                return !state.compareAndSet(0, -1) && state.get() == 2;
            }
        };
        Worker worker = new Worker() {
            @Override public void execute(Runnable r) {
                try { workerExec.execute(r); } catch (Throwable ignored) {}
            }
            @Override public Object schedule(Runnable r, long delayMs) {
                try { return workerExec.schedule(r, delayMs, TimeUnit.MILLISECONDS); } catch (Throwable ignored) { return null; }
            }
            @Override public void cancel(Object handle) {
                if (handle instanceof ScheduledFuture<?> f) f.cancel(false);
            }
        };
        HardwarePort hw = new HardwarePort() {
            @Override public boolean isCapable() {
                TvdClient c = tvdClient;
                return c != null && c.hasBrightnessV1();
            }
            @Override public TvdClient.Result setValue(int valueByte) {
                TvdClient c = tvdClient;
                return c == null ? TvdClient.Result.unhandled() : c.setBrightness(valueByte);
            }
            @Override public TvdClient.Result reset() {
                TvdClient c = tvdClient;
                return c == null ? TvdClient.Result.unhandled() : c.resetBrightness();
            }
            @Override public TvdClient.Result grantOverlay() {
                TvdClient c = tvdClient;
                return c == null ? TvdClient.Result.unhandled() : c.grantBrightnessOverlay();
            }
        };
        SurfaceSink sink = new SurfaceSink() {
            @Override public boolean canOverlay() { return dimmer.canOverlay(); }
            @Override public float maxObscuringOpacity() { return dimmer.maxObscuringOpacity(); }
            @Override public boolean hasHomeSink() { return dimmer.hasHomeSink(); }
            @Override public boolean applyOverlay(int hybridAlpha) { return dimmer.applyOverlay(hybridAlpha); }
            @Override public boolean applyLauncher(int alpha) { return dimmer.applyLauncher(alpha); }
            @Override public void clearAll() { dimmer.clearAll(); }
        };
        coordinator = new Coordinator(SystemClock::uptimeMillis, prefs, main, worker, hw, sink);
        coordinator.start();
    }

    void bindServer(TvdClient client, boolean hybrid) {
        this.tvdClient = client;
        coordinator.bindServer(client, hybrid);
    }

    void clearServer(TvdClient client) {
        if (this.tvdClient == client) this.tvdClient = null;
        coordinator.clearServer(client);
    }

    void onServiceDestroyed() {
        this.tvdClient = null;
        coordinator.onServiceDestroyed();
    }

    void attachHome(FrameLayout root, int insertBeforeIndex) {
        dimmer.attachHome(root, insertBeforeIndex);
        coordinator.setHomeVisible(true);
    }

    void detachHome(FrameLayout root) {
        coordinator.setHomeVisible(false);
        dimmer.detachHome(root);
    }

    void setHomeVisible(boolean visible) {
        coordinator.setHomeVisible(visible);
    }

    void setTrayOpen(boolean open) {
        coordinator.setTrayOpen(open);
    }

    void setBlocker(Blocker blocker, boolean active) {
        coordinator.setBlocker(blocker, active);
    }

    void addListener(Listener l) {
        coordinator.addListener(l);
    }

    void removeListener(Listener l) {
        coordinator.removeListener(l);
    }

    boolean canOfferOverlayGrant() {
        return coordinator.canOfferOverlayGrant();
    }

    boolean hasOverlayPermission() {
        return coordinator.hasOverlayPermission();
    }

    boolean wasOverlayGrantAttempted() {
        return coordinator.wasOverlayGrantAttempted();
    }

    void requestOverlayGrant() {
        coordinator.requestOverlayGrant();
    }

    @Override
    public BrightnessPolicy.Snapshot snapshot() {
        return coordinator.snapshot();
    }

    @Override
    public BrightnessPolicy.Result setPercent(int percent, boolean fromRemote) {
        return coordinator.setPercent(percent, fromRemote);
    }

    @Override
    public BrightnessPolicy.Result reset(boolean fromRemote) {
        return coordinator.reset(fromRemote);
    }
}
