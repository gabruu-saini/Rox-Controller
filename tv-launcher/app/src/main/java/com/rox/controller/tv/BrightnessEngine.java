package com.rox.controller.tv;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.widget.FrameLayout;

import org.json.JSONObject;

import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Single application-scoped authority for TV brightness level, software dim surface, optional
 * hardware write via {@code tvd}, persistence, coalescing, and blocker coordination.
 */
final class BrightnessEngine implements BrightnessPolicy.Port {
    static final long COALESCE_MS = 180L;
    static final long MAIN_WAIT_MS = 500L;
    static final long LOCAL_RESET_PRIORITY_MS = 5_000L;
    static final long HW_PROBE_CACHE_MS = 10_000L;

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
        /** Non-blocking cached capability check safe on the main thread (no TCP/IO). */
        boolean isCapableCached();
        /** Blocking capability probe invoked strictly on the background worker executor. */
        boolean probeCapable();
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
        /** Called on the main thread right before dimmer opacity increases. */
        default void onBeforeSnapshot(BrightnessPolicy.Snapshot upcoming) {}
        void onSnapshot(BrightnessPolicy.Snapshot snap);
    }

    interface BindGuard {
        boolean runIfActive(Runnable apply);
    }

    /** Pure-Java coordinator testable on the host JVM with zero Android SDK dependencies. */
    static final class Coordinator implements BrightnessPolicy.Port {
        private final Clock clock;
        private final Prefs prefs;
        private final MainExecutor main;
        private final Worker worker;
        private final HardwarePort hw;
        private final SurfaceSink sink;
        private final Consumer<String> warnLog;
        private final CopyOnWriteArraySet<Listener> listeners = new CopyOnWriteArraySet<>();
        private final String bootEpoch;
        private final Object prefsLock = new Object();
        private final Object prefsCommitLock = new Object();
        private final Object bindLock = new Object();
        private long lifecycleGen;
        private boolean diskHwPending;
        private boolean diskGrantAttempted;
        private volatile boolean prefsLoaded;
        private boolean prefsLoadPending;
        private boolean prefsLoadInFlight;
        private long hwWriteSeq;
        private long prefSnapshotSeq;
        private long prefCommitSeq;
        private int latestPrefPercent = 100;
        private boolean latestPrefAttempted;
        private boolean latestPrefGranted;

        // Main-thread state
        private int percent = 100;
        private boolean hwMayBeAdjusted;
        private boolean pendingHwReset;
        private boolean hwWritePendingRecovery;
        private volatile boolean grantAttempted;
        private boolean everGranted;
        private boolean readinessKnown;
        private boolean hybridReady;
        private boolean serviceBound;
        private boolean hwCapable;
        private boolean hwProbeInFlight;
        private long lastHwProbeMs = -HW_PROBE_CACHE_MS;
        private boolean trayOpen;
        private boolean statusBlocked;
        private boolean pairingBlocked;
        private boolean homeVisible;
        private boolean initLoaded;
        private boolean userActed;
        private boolean storageFailed;
        private volatile boolean grantInFlight;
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
        private Long queuedHwResetSeq;
        private long queuedHwEpoch;
        private long queuedHwGen;
        private volatile BrightnessPolicy.Snapshot cachedSnapshot;
        private Object serverToken;

        Coordinator(Clock clock, Prefs prefs, MainExecutor main, Worker worker,
                    HardwarePort hw, SurfaceSink sink) {
            this(clock, prefs, main, worker, hw, sink,
                    java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        }

        Coordinator(Clock clock, Prefs prefs, MainExecutor main, Worker worker,
                    HardwarePort hw, SurfaceSink sink, String bootEpoch) {
            this(clock, prefs, main, worker, hw, sink, bootEpoch, null);
        }

        Coordinator(Clock clock, Prefs prefs, MainExecutor main, Worker worker,
                    HardwarePort hw, SurfaceSink sink, String bootEpoch, Consumer<String> warnLog) {
            this.clock = clock;
            this.prefs = prefs;
            this.main = main;
            this.worker = worker;
            this.hw = hw;
            this.sink = sink;
            this.warnLog = warnLog;
            this.bootEpoch = (bootEpoch == null || bootEpoch.isEmpty()) ? "0" : bootEpoch;
            this.cachedSnapshot = new BrightnessPolicy.Snapshot(
                    100, BrightnessPolicy.Scope.OFF, hwStatus, null, revision, 0, this.bootEpoch);
        }

        private void logWarn(String msg) {
            if (warnLog != null) {
                try { warnLog.accept(msg); } catch (Throwable ignored) {}
            }
        }

        void start() {
            synchronized (prefsLock) {
                if (prefsLoaded) return;
                prefsLoadPending = true;
            }
            retryPrefsLoadIfNeeded();
        }

        private void retryPrefsLoadIfNeeded() {
            if (prefsLoaded) return;
            synchronized (prefsLock) {
                if (prefsLoaded || !prefsLoadPending || prefsLoadInFlight) return;
                prefsLoadInFlight = true;
            }
            try {
                worker.execute(() -> {
                    final int savedP;
                    final boolean savedHw;
                    final boolean savedAttempt;
                    final boolean savedGranted;
                    boolean loadedOk = false;
                    try {
                        savedP = prefs.loadPercent();
                        savedHw = prefs.loadHwPending();
                        savedAttempt = prefs.loadGrantAttempted();
                        savedGranted = prefs.loadEverGranted();
                        loadedOk = true;
                    } finally {
                        if (!loadedOk) {
                            synchronized (prefsLock) {
                                prefsLoadInFlight = false;
                            }
                        }
                    }
                    synchronized (prefsLock) {
                        if (prefCommitSeq == 0 && hwWriteSeq == 0) {
                            diskHwPending = savedHw;
                        } else if (savedHw) {
                            diskHwPending = true;
                        }
                        if (savedAttempt) {
                            diskGrantAttempted = true;
                        }
                    }
                    try {
                        main.post(() -> {
                            boolean finished = false;
                            try {
                                if (initLoaded) return;
                                initLoaded = true;
                                finished = true;
                                if (!userActed) {
                                    grantAttempted = savedAttempt;
                                    everGranted = everGranted || savedGranted;
                                    percent = BrightnessPolicy.clampPercent(savedP);
                                    hwMayBeAdjusted = savedHw;
                                    if (savedHw) {
                                        hwStatus = BrightnessPolicy.Hardware.UNCERTAIN;
                                    }
                                } else {
                                    grantAttempted = grantAttempted || savedAttempt;
                                    everGranted = everGranted || savedGranted;
                                    if (savedHw) {
                                        hwMayBeAdjusted = true;
                                    }
                                }
                                synchronized (prefsLock) {
                                    prefsLoaded = true;
                                    prefsLoadPending = false;
                                    prefsLoadInFlight = false;
                                    if (diskGrantAttempted) grantAttempted = true;
                                    latestPrefPercent = percent;
                                    latestPrefAttempted = grantAttempted || diskGrantAttempted;
                                    latestPrefGranted = everGranted;
                                    prefSnapshotSeq++;
                                }
                            } finally {
                                if (!finished) {
                                    synchronized (prefsLock) {
                                        prefsLoadInFlight = false;
                                    }
                                }
                            }
                            if (userActed) {
                                if (pendingHwReset) {
                                    if (savedHw || hwMayBeAdjusted || isDiskHwPending()) {
                                        if (isHwEligibleCached()) {
                                            hwStatus = BrightnessPolicy.Hardware.PENDING;
                                            if (!hwOpInFlight && !queuedHwReset) {
                                                persistAsync(percent, true, everGranted, false);
                                                scheduleHwReset(serviceEpoch, commandGen);
                                            } else {
                                                persistAsync(percent, true, everGranted, false);
                                            }
                                        } else {
                                            hwStatus = BrightnessPolicy.Hardware.UNCERTAIN;
                                            persistAsync(percent, true, everGranted, false);
                                        }
                                    } else if (!hwOpInFlight && !queuedHwReset) {
                                        pendingHwReset = false;
                                        if (percent == 100) {
                                            hwWritePendingRecovery = false;
                                        }
                                        refreshHwIdleStatus();
                                        persistAsync(percent, false, everGranted, false);
                                        if (percent < 100 && isHwEligibleCached()
                                                && queuedHwValue == null && scheduledHw == null
                                                && hwStatus != BrightnessPolicy.Hardware.DENIED
                                                && hwStatus != BrightnessPolicy.Hardware.FAILED) {
                                            hwStatus = BrightnessPolicy.Hardware.PENDING;
                                            scheduleHwWrite(BrightnessPolicy.percentToByte(percent),
                                                    serviceEpoch, commandGen);
                                        }
                                    }
                                } else {
                                    if (savedHw && hwStatus != BrightnessPolicy.Hardware.WRITTEN
                                            && hwStatus != BrightnessPolicy.Hardware.PENDING) {
                                        hwStatus = BrightnessPolicy.Hardware.UNCERTAIN;
                                    }
                                    persistAsync(percent, hwMayBeAdjusted || pendingHwReset,
                                            everGranted, false);
                                    if (percent == 100 && !savedHw && !hwMayBeAdjusted
                                            && !isDiskHwPending() && !hwOpInFlight && !pendingHwReset) {
                                        if (!queuedHwReset && queuedHwValue != null && queuedHwValue == 255) {
                                            cancelScheduledHw();
                                            queuedHwValue = null;
                                        }
                                        hwWritePendingRecovery = false;
                                        if (hwStatus == BrightnessPolicy.Hardware.PENDING
                                                && queuedHwValue == null && scheduledHw == null) {
                                            refreshHwIdleStatus();
                                        }
                                    } else if (hwWritePendingRecovery && isHwEligibleCached()
                                            && !hwOpInFlight && queuedHwValue == null && scheduledHw == null
                                            && hwStatus != BrightnessPolicy.Hardware.DENIED
                                            && hwStatus != BrightnessPolicy.Hardware.FAILED) {
                                        hwStatus = BrightnessPolicy.Hardware.PENDING;
                                        scheduleHwWrite(percent == 100 ? 255 : BrightnessPolicy.percentToByte(percent),
                                                serviceEpoch, commandGen);
                                    }
                                }
                            }
                            if (readinessKnown) {
                                reconcileOnMain(false);
                            } else {
                                publishOnMain();
                            }
                        });
                    } catch (Throwable ignored) {
                        synchronized (prefsLock) {
                            prefsLoadInFlight = false;
                        }
                    }
                });
            } catch (Throwable ignored) {
                synchronized (prefsLock) {
                    prefsLoadInFlight = false;
                }
            }
        }

        private boolean isDiskHwPending() {
            synchronized (prefsLock) {
                return diskHwPending;
            }
        }

        boolean isPrefsLoaded() {
            return prefsLoaded;
        }

        boolean hasQueuedHwWrite() {
            return queuedHwValue != null;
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
            bindServer(token, hybrid, null, null);
        }

        void bindServer(Object token, boolean hybrid, BindGuard guard) {
            bindServer(token, hybrid, guard, null);
        }

        void bindServer(Object token, boolean hybrid, BindGuard guard, Runnable onBound) {
            final long expectedGen;
            synchronized (bindLock) {
                expectedGen = lifecycleGen;
            }
            runOnMainNow(() -> {
                boolean[] bound = {false};
                Runnable apply = () -> {
                    synchronized (bindLock) {
                        if (expectedGen != lifecycleGen) return;
                        if (onBound != null) onBound.run();
                        serverToken = token;
                        serviceBound = true;
                        readinessKnown = true;
                        hybridReady = hybrid;
                        serviceEpoch++;
                        hwCapable = false;
                        hwProbeInFlight = false;
                        lastHwProbeMs = -HW_PROBE_CACHE_MS;
                        if (sink.canOverlay()) everGranted = true;
                        bound[0] = true;
                    }
                };
                if (guard != null) {
                    guard.runIfActive(apply);
                } else {
                    apply.run();
                }
                if (!bound[0]) return;
                retryPrefsLoadIfNeeded();
                if (hybrid) requestHwProbeIfStale(true);
                refreshHwIdleStatus();
                reconcileOnMain(false);
            });
        }

        boolean isServiceBound() {
            synchronized (bindLock) {
                return serviceBound;
            }
        }

        boolean isPendingHwReset() {
            return pendingHwReset;
        }

        boolean isHwWritePendingRecovery() {
            return hwWritePendingRecovery;
        }

        boolean isHwProbeInFlight() {
            return hwProbeInFlight;
        }

        void clearServer(Object token) {
            synchronized (bindLock) {
                if (serverToken == null || serverToken == token) {
                    lifecycleGen++;
                }
            }
            runOnMainNow(() -> {
                synchronized (bindLock) {
                    if (serverToken != token) return;
                    serverToken = null;
                    serviceBound = false;
                    hybridReady = false;
                    hwCapable = false;
                    hwProbeInFlight = false;
                    lastHwProbeMs = -HW_PROBE_CACHE_MS;
                    serviceEpoch++;
                }
                cancelScheduledHw();
                queuedHwValue = null;
                queuedHwReset = false;
                queuedHwResetSeq = null;
                sink.clearAll();
                scope = percent < 100 ? BrightnessPolicy.Scope.DEFERRED : BrightnessPolicy.Scope.OFF;
                dimAlpha = percent < 100 ? BrightnessPolicy.hybridAlpha(BrightnessPolicy.percentToByte(percent)) : 0;
                refreshHwIdleStatus();
                revision++;
                publishOnMain();
            });
        }

        void onServiceDestroyed() {
            synchronized (bindLock) {
                lifecycleGen++;
            }
            runOnMainNow(() -> {
                synchronized (bindLock) {
                    serverToken = null;
                    serviceBound = false;
                    hybridReady = false;
                    hwCapable = false;
                    hwProbeInFlight = false;
                    lastHwProbeMs = -HW_PROBE_CACHE_MS;
                    serviceEpoch++;
                    commandGen++;
                }
                cancelScheduledHw();
                queuedHwValue = null;
                queuedHwReset = false;
                queuedHwResetSeq = null;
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
                retryPrefsLoadIfNeeded();
                homeVisible = visible;
                reconcileOnMain(false);
            });
        }

        void setTrayOpen(boolean open) {
            runOnMainNow(() -> {
                retryPrefsLoadIfNeeded();
                if (trayOpen == open) return;
                trayOpen = open;
                if (open) requestHwProbeIfStale(false);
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
                retryPrefsLoadIfNeeded();
                if (sink.canOverlay()) {
                    everGranted = true;
                    persistAsync(percent, hwMayBeAdjusted || pendingHwReset, true, false);
                }
                reconcileOnMain(false);
            });
        }

        void onScreenChanged() {
            runOnMainNow(() -> {
                retryPrefsLoadIfNeeded();
                reconcileOnMain(false);
            });
        }

        boolean canOfferOverlayGrant() {
            BrightnessPolicy.Snapshot s = cachedSnapshot;
            return s.percent == 100 && !hasHardwareOwnership() && isHwEligibleCached()
                    && !sink.canOverlay() && !everGranted && !grantAttempted && !grantInFlight;
        }

        boolean hasHardwareOwnership() {
            return hwMayBeAdjusted
                    || pendingHwReset
                    || hwStatus == BrightnessPolicy.Hardware.WRITTEN
                    || hwStatus == BrightnessPolicy.Hardware.PENDING
                    || hwStatus == BrightnessPolicy.Hardware.UNCERTAIN;
        }

        boolean hasOverlayPermission() {
            return sink.canOverlay();
        }

        boolean wasOverlayGrantAttempted() {
            return grantAttempted;
        }

        boolean isGrantInFlight() {
            return grantInFlight;
        }

        boolean isStorageFailed() {
            return storageFailed;
        }

        void requestOverlayGrant() {
            runOnMainNow(() -> {
                retryPrefsLoadIfNeeded();
                if (!isHwEligibleCached()) {
                    requestHwProbeIfStale(false);
                    return;
                }
                if (sink.canOverlay()) {
                    everGranted = true;
                    persistAsync(percent, hwMayBeAdjusted || pendingHwReset, true, false);
                    reconcileOnMain(false);
                    return;
                }
                if (grantAttempted || everGranted || grantInFlight) return;
                grantInFlight = true;
                long epoch = serviceEpoch;
                try {
                    worker.execute(() -> {
                        if (!prefsLoaded) {
                            grantInFlight = false;
                            retryPrefsLoadIfNeeded();
                            main.post(this::publishOnMain);
                            return;
                        }
                        boolean saved = false;
                        boolean threw = false;
                        boolean abortedUnloaded = false;
                        boolean abortedAlreadyAttempted = false;
                        try {
                            synchronized (prefsCommitLock) {
                                final boolean prevAttempted;
                                final boolean prevLatestAttempted;
                                final int snapP;
                                final boolean snapGr;
                                final boolean effectiveHw;
                                final long snapSeq;
                                synchronized (prefsLock) {
                                    if (!prefsLoaded) {
                                        abortedUnloaded = true;
                                        prevAttempted = false;
                                        prevLatestAttempted = false;
                                        snapP = 100;
                                        snapGr = false;
                                        effectiveHw = false;
                                        snapSeq = 0;
                                    } else {
                                        prevAttempted = grantAttempted;
                                        prevLatestAttempted = latestPrefAttempted;
                                        if (prevAttempted || diskGrantAttempted) {
                                            if (diskGrantAttempted) {
                                                grantAttempted = true;
                                                latestPrefAttempted = true;
                                            }
                                            abortedAlreadyAttempted = true;
                                            snapP = 100;
                                            snapGr = false;
                                            effectiveHw = false;
                                            snapSeq = 0;
                                        } else {
                                            grantAttempted = true;
                                            latestPrefAttempted = true;
                                            snapP = latestPrefPercent;
                                            snapGr = latestPrefGranted;
                                            effectiveHw = diskHwPending;
                                            snapSeq = ++prefSnapshotSeq; // non-hardware save: no hwWriteSeq bump
                                        }
                                    }
                                }
                                if (!abortedUnloaded && !abortedAlreadyAttempted) {
                                    try {
                                        saved = prefs.save(snapP, effectiveHw, true, snapGr);
                                    } catch (Throwable t) {
                                        saved = false;
                                        threw = true;
                                        logWarn("Overlay grant attempt persistence error: "
                                                + t.getClass().getSimpleName());
                                    }
                                    if (saved) {
                                        synchronized (prefsLock) {
                                            diskGrantAttempted = true;
                                            if (snapSeq > prefCommitSeq) prefCommitSeq = snapSeq;
                                        }
                                    } else {
                                        synchronized (prefsLock) {
                                            if (!prevAttempted && !diskGrantAttempted) {
                                                grantAttempted = false;
                                                latestPrefAttempted = prevLatestAttempted;
                                            }
                                        }
                                        if (!threw) {
                                            logWarn("Overlay grant attempt persistence failed");
                                        }
                                    }
                                }
                            }
                            if (abortedUnloaded) {
                                grantInFlight = false;
                                retryPrefsLoadIfNeeded();
                                main.post(this::publishOnMain);
                                return;
                            }
                            if (abortedAlreadyAttempted) {
                                grantInFlight = false;
                                main.post(this::publishOnMain);
                                return;
                            }
                            if (!saved) {
                                grantInFlight = false;
                                main.post(() -> {
                                    storageFailed = true;
                                    publishOnMain();
                                });
                                return;
                            }
                            main.post(this::publishOnMain);
                            TvdClient.Result res = hw.grantOverlay();
                            boolean grantedNow = res != null && res.ok && sink.canOverlay();
                            grantInFlight = false;
                            main.post(() -> {
                                if (grantedNow) everGranted = true;
                                persistAsync(percent, hwMayBeAdjusted || pendingHwReset,
                                        everGranted, false);
                                if (epoch == serviceEpoch) {
                                    reconcileOnMain(true);
                                } else {
                                    publishOnMain();
                                }
                            });
                        } finally {
                            grantInFlight = false;
                        }
                    });
                } catch (Throwable ignored) {
                    grantInFlight = false;
                    publishOnMain();
                }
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
            retryPrefsLoadIfNeeded();
            long now = clock.nowMs();
            if (fromRemote && now < localResetPriorityUntilMs) {
                return BrightnessPolicy.Result.err(409, "local_reset", cachedSnapshot);
            }
            userActed = true;
            percent = p;
            commandGen++;
            long gen = commandGen;
            long epoch = serviceEpoch;
            updateLatestPrefsLocked(percent, everGranted);
            requestHwProbeIfStale(false);
            boolean eligible = isHwEligibleCached();
            boolean useHybrid = useHybridProfile(eligible);
            boolean deferUnloaded100 = p == 100 && !pendingHwReset && !prefsLoaded
                    && !hwOpInFlight && !hwMayBeAdjusted;
            if (p == 100) {
                systemValue = null;
                if (pendingHwReset) {
                    hwStatus = eligible ? BrightnessPolicy.Hardware.PENDING : BrightnessPolicy.Hardware.UNCERTAIN;
                } else if (deferUnloaded100) {
                    if (!queuedHwReset) {
                        cancelScheduledHw();
                        queuedHwValue = null;
                    }
                    hwWritePendingRecovery = true;
                    refreshHwIdleStatus();
                } else if (eligible || hasHardwareOwnership()) {
                    hwStatus = BrightnessPolicy.Hardware.PENDING;
                } else {
                    cancelScheduledHw();
                    queuedHwValue = null;
                    queuedHwReset = false;
                    queuedHwResetSeq = null;
                    hwWritePendingRecovery = !prefsLoaded;
                    hwStatus = BrightnessPolicy.Hardware.UNAVAILABLE;
                }
            } else {
                if (pendingHwReset) {
                    systemValue = null;
                    hwStatus = eligible ? BrightnessPolicy.Hardware.PENDING : BrightnessPolicy.Hardware.UNCERTAIN;
                } else if (eligible) {
                    hwStatus = BrightnessPolicy.Hardware.PENDING;
                    systemValue = null;
                } else if (!useHybrid) {
                    hwStatus = BrightnessPolicy.Hardware.UNAVAILABLE;
                    systemValue = null;
                }
            }
            boolean isHwMutation = pendingHwReset
                    || (p == 100 ? (!deferUnloaded100 && (eligible || hasHardwareOwnership())) : eligible);
            long writeSeq = persistAsync(percent, hwMayBeAdjusted || pendingHwReset,
                    everGranted, isHwMutation);
            reconcileOnMain(true);
            if (gen == commandGen && epoch == serviceEpoch) {
                if (pendingHwReset) {
                    if (eligible && prefsLoaded) {
                        scheduleHwReset(epoch, gen, writeSeq);
                    }
                } else if (p == 100) {
                    if (!prefsLoaded && !hwOpInFlight && !hwMayBeAdjusted) {
                        if (!queuedHwReset) {
                            cancelScheduledHw();
                            queuedHwValue = null;
                        }
                        hwWritePendingRecovery = true;
                        retryPrefsLoadIfNeeded();
                        refreshHwIdleStatus();
                        reconcileOnMain(false);
                    } else if (eligible || hasHardwareOwnership()) {
                        scheduleHwWrite(255, epoch, gen);
                    }
                } else if (eligible) {
                    scheduleHwWrite(BrightnessPolicy.percentToByte(p), epoch, gen);
                }
            }
            return BrightnessPolicy.Result.ok(cachedSnapshot);
        }

        private BrightnessPolicy.Result applyResetOnMain(boolean fromRemote) {
            retryPrefsLoadIfNeeded();
            userActed = true;
            if (!fromRemote) {
                localResetPriorityUntilMs = clock.nowMs() + LOCAL_RESET_PRIORITY_MS;
            }
            percent = 100;
            commandGen++;
            long gen = commandGen;
            long epoch = serviceEpoch;
            updateLatestPrefsLocked(100, everGranted);
            cancelScheduledHw();
            queuedHwValue = null;
            systemValue = null;
            sink.clearAll();
            boolean loaded = prefsLoaded;
            boolean needRelease = hasHardwareOwnership() || pendingHwReset || !loaded;
            requestHwProbeIfStale(false);
            boolean eligible = isHwEligibleCached();
            if (!loaded) {
                pendingHwReset = true;
                hwStatus = BrightnessPolicy.Hardware.UNCERTAIN;
                reconcileOnMain(true);
                return BrightnessPolicy.Result.ok(cachedSnapshot);
            }
            if (needRelease && eligible) {
                pendingHwReset = true;
                hwStatus = BrightnessPolicy.Hardware.PENDING;
            } else if (!needRelease) {
                pendingHwReset = false;
                hwWritePendingRecovery = false;
                refreshHwIdleStatus();
            } else {
                pendingHwReset = true;
                hwStatus = BrightnessPolicy.Hardware.UNCERTAIN;
            }
            long resetWriteSeq = persistAsync(100, hwMayBeAdjusted || pendingHwReset,
                    everGranted, needRelease);
            reconcileOnMain(true);
            if (needRelease && eligible && pendingHwReset && gen == commandGen && epoch == serviceEpoch) {
                scheduleHwReset(epoch, gen, resetWriteSeq);
            }
            return BrightnessPolicy.Result.ok(cachedSnapshot);
        }

        private boolean isHwEligibleCached() {
            return serviceBound && hybridReady && hwCapable && hw.isCapableCached();
        }

        private void requestHwProbeIfStale(boolean force) {
            if (!serviceBound || !hybridReady || hwProbeInFlight) return;
            long now = clock.nowMs();
            if (!force && lastHwProbeMs >= 0 && (now - lastHwProbeMs) < HW_PROBE_CACHE_MS) {
                return;
            }
            hwProbeInFlight = true;
            final long epoch = serviceEpoch;
            try {
                worker.execute(() -> {
                    boolean cap = false;
                    try {
                        cap = hw.probeCapable();
                    } catch (Throwable ignored) {
                        cap = false;
                    } finally {
                        final boolean finalCap = cap;
                        main.post(() -> {
                            if (epoch != serviceEpoch) return;
                            hwProbeInFlight = false;
                            hwCapable = finalCap;
                            lastHwProbeMs = clock.nowMs();
                            refreshHwIdleStatus();
                            if (!prefsLoaded) {
                                if (finalCap && !pendingHwReset
                                        && userActed && (percent < 100 || hwWritePendingRecovery) && !hwMayBeAdjusted
                                        && !hwOpInFlight && queuedHwValue == null && scheduledHw == null
                                        && hwStatus != BrightnessPolicy.Hardware.DENIED
                                        && hwStatus != BrightnessPolicy.Hardware.FAILED) {
                                    hwWritePendingRecovery = true;
                                }
                                retryPrefsLoadIfNeeded();
                                reconcileOnMain(false);
                                return;
                            }
                            if (finalCap && pendingHwReset && !hwOpInFlight && !queuedHwReset) {
                                hwStatus = BrightnessPolicy.Hardware.PENDING;
                                scheduleHwReset(epoch, commandGen);
                            } else if (finalCap && (hwWritePendingRecovery
                                    || (userActed && percent < 100 && !hwMayBeAdjusted))
                                    && !hwOpInFlight && queuedHwValue == null && scheduledHw == null
                                    && hwStatus != BrightnessPolicy.Hardware.DENIED
                                    && hwStatus != BrightnessPolicy.Hardware.FAILED) {
                                hwStatus = BrightnessPolicy.Hardware.PENDING;
                                scheduleHwWrite(percent == 100 ? 255 : BrightnessPolicy.percentToByte(percent),
                                        epoch, commandGen);
                            }
                            reconcileOnMain(false);
                        });
                    }
                });
            } catch (Throwable ignored) {
                hwProbeInFlight = false;
            }
        }

        private boolean useHybridProfile(boolean hwEligible) {
            return hwEligible || hwMayBeAdjusted || pendingHwReset
                    || hwStatus == BrightnessPolicy.Hardware.PENDING
                    || hwStatus == BrightnessPolicy.Hardware.WRITTEN
                    || hwStatus == BrightnessPolicy.Hardware.UNCERTAIN;
        }

        private void refreshHwIdleStatus() {
            if (hwMayBeAdjusted || pendingHwReset) {
                if (hwStatus != BrightnessPolicy.Hardware.WRITTEN && hwStatus != BrightnessPolicy.Hardware.PENDING) {
                    hwStatus = BrightnessPolicy.Hardware.UNCERTAIN;
                }
            } else if (isHwEligibleCached()) {
                if (hwStatus != BrightnessPolicy.Hardware.DENIED && hwStatus != BrightnessPolicy.Hardware.FAILED) {
                    hwStatus = BrightnessPolicy.Hardware.IDLE;
                }
            } else {
                hwStatus = BrightnessPolicy.Hardware.UNAVAILABLE;
            }
        }

        private void notifyBeforeDimIncrease(int oldActiveDim, int upcomingAlpha, BrightnessPolicy.Scope upcomingScope) {
            if (upcomingAlpha <= oldActiveDim) return;
            BrightnessPolicy.Snapshot upcoming = new BrightnessPolicy.Snapshot(
                    percent, upcomingScope, hwStatus, systemValue, revision + 1, upcomingAlpha, bootEpoch);
            for (Listener l : listeners) {
                try { l.onBeforeSnapshot(upcoming); } catch (Throwable ignored) {}
            }
        }

        private void reconcileOnMain(boolean forceBump) {
            requestHwProbeIfStale(false);
            boolean eligible = isHwEligibleCached();
            boolean useHybrid = useHybridProfile(eligible);
            int v = BrightnessPolicy.percentToByte(percent);
            int targetAlpha = percent == 100 ? 0
                    : useHybrid ? BrightnessPolicy.hybridAlpha(v) : BrightnessPolicy.launcherAlpha(percent);

            int oldActiveDim = (scope == BrightnessPolicy.Scope.OFF || scope == BrightnessPolicy.Scope.DEFERRED)
                    ? 0 : dimAlpha;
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
                if (homeVisible && sink.hasHomeSink()) {
                    notifyBeforeDimIncrease(oldActiveDim, targetAlpha, BrightnessPolicy.Scope.LAUNCHER);
                    if (sink.applyLauncher(targetAlpha)) {
                        nextScope = BrightnessPolicy.Scope.LAUNCHER;
                    } else {
                        sink.clearAll();
                        nextScope = BrightnessPolicy.Scope.DEFERRED;
                    }
                } else {
                    sink.clearAll();
                    nextScope = BrightnessPolicy.Scope.DEFERRED;
                }
            } else if (serviceBound && sink.canOverlay()) {
                // Overlay scope always uses the hybrid profile (<= 127).
                int ovTarget = BrightnessPolicy.capForObscuringOpacity(
                        BrightnessPolicy.hybridAlpha(v), sink.maxObscuringOpacity());
                if (ovTarget > 0) {
                    notifyBeforeDimIncrease(oldActiveDim, ovTarget, BrightnessPolicy.Scope.OVERLAY);
                }
                if (sink.applyOverlay(ovTarget)) {
                    nextScope = BrightnessPolicy.Scope.OVERLAY;
                    effectiveAlpha = ovTarget;
                } else if (homeVisible && sink.hasHomeSink()) {
                    notifyBeforeDimIncrease(oldActiveDim, targetAlpha, BrightnessPolicy.Scope.LAUNCHER);
                    if (sink.applyLauncher(targetAlpha)) {
                        nextScope = BrightnessPolicy.Scope.LAUNCHER;
                    } else {
                        sink.clearAll();
                        nextScope = BrightnessPolicy.Scope.DEFERRED;
                    }
                } else {
                    sink.clearAll();
                    nextScope = BrightnessPolicy.Scope.DEFERRED;
                }
            } else if (homeVisible && sink.hasHomeSink()) {
                notifyBeforeDimIncrease(oldActiveDim, targetAlpha, BrightnessPolicy.Scope.LAUNCHER);
                if (sink.applyLauncher(targetAlpha)) {
                    nextScope = BrightnessPolicy.Scope.LAUNCHER;
                } else {
                    sink.clearAll();
                    nextScope = BrightnessPolicy.Scope.DEFERRED;
                }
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
                    percent, scope, hwStatus, systemValue, revision, dimAlpha, bootEpoch);
            cachedSnapshot = snap;
            for (Listener l : listeners) {
                try { l.onSnapshot(snap); } catch (Throwable ignored) {}
            }
        }

        private void updateLatestPrefsLocked(int p, boolean granted) {
            synchronized (prefsLock) {
                latestPrefPercent = p;
                latestPrefAttempted = grantAttempted || diskGrantAttempted;
                latestPrefGranted = granted;
                prefSnapshotSeq++;
            }
        }

        private long persistAsync(int p, boolean hwPending, boolean granted, boolean isHwMutation) {
            final long reqSeq;
            final long writeSeq;
            synchronized (prefsLock) {
                if (!prefsLoaded) {
                    return hwWriteSeq;
                }
                latestPrefPercent = p;
                latestPrefAttempted = grantAttempted || diskGrantAttempted;
                latestPrefGranted = granted;
                if (isHwMutation) hwWriteSeq++;
                writeSeq = hwWriteSeq;
                reqSeq = ++prefSnapshotSeq;
            }
            try {
                worker.execute(() -> {
                    boolean ok = true;
                    synchronized (prefsCommitLock) {
                        final int snapP;
                        final boolean snapAtt;
                        final boolean snapGr;
                        final boolean effectiveHw;
                        final long snapSeq;
                        synchronized (prefsLock) {
                            if (!prefsLoaded || reqSeq < prefCommitSeq) {
                                return;
                            }
                            snapP = latestPrefPercent;
                            snapAtt = latestPrefAttempted || grantAttempted || diskGrantAttempted;
                            snapGr = latestPrefGranted;
                            effectiveHw = hwPending || diskHwPending;
                            snapSeq = prefSnapshotSeq;
                        }
                        ok = prefs.save(snapP, effectiveHw, snapAtt, snapGr);
                        if (ok) {
                            synchronized (prefsLock) {
                                if (effectiveHw) diskHwPending = true;
                                if (snapAtt) diskGrantAttempted = true;
                                if (snapSeq > prefCommitSeq) prefCommitSeq = snapSeq;
                            }
                        }
                    }
                    if (!ok) {
                        main.post(() -> storageFailed = true);
                    }
                });
            } catch (Throwable ignored) {
                storageFailed = true;
            }
            return writeSeq;
        }

        private void persistClearHwAsync(long expectedWriteSeq) {
            try {
                worker.execute(() -> {
                    boolean ok = true;
                    synchronized (prefsCommitLock) {
                        final int snapP;
                        final boolean snapAtt;
                        final boolean snapGr;
                        final long snapSeq;
                        synchronized (prefsLock) {
                            if (!prefsLoaded || hwWriteSeq != expectedWriteSeq) {
                                return;
                            }
                            snapP = latestPrefPercent;
                            snapAtt = latestPrefAttempted || grantAttempted || diskGrantAttempted;
                            snapGr = latestPrefGranted;
                            snapSeq = ++prefSnapshotSeq;
                        }
                        ok = prefs.save(snapP, false, snapAtt, snapGr);
                        if (ok) {
                            synchronized (prefsLock) {
                                if (hwWriteSeq == expectedWriteSeq) {
                                    diskHwPending = false;
                                }
                                if (snapAtt) diskGrantAttempted = true;
                                if (snapSeq > prefCommitSeq) prefCommitSeq = snapSeq;
                            }
                        }
                    }
                    if (!ok) {
                        main.post(() -> storageFailed = true);
                    }
                });
            } catch (Throwable ignored) {
                storageFailed = true;
            }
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
            queuedHwResetSeq = null;
            queuedHwEpoch = epoch;
            queuedHwGen = gen;
            scheduledHw = worker.schedule(() -> main.post(() -> {
                scheduledHw = null;
                pumpHwOnMain();
            }), COALESCE_MS);
            if (scheduledHw == null) {
                queuedHwValue = null;
                queuedHwReset = false;
                queuedHwResetSeq = null;
                if (epoch == serviceEpoch && gen == commandGen) {
                    hwWritePendingRecovery = true;
                    hwStatus = hwMayBeAdjusted ? BrightnessPolicy.Hardware.UNCERTAIN
                            : BrightnessPolicy.Hardware.UNAVAILABLE;
                    reconcileOnMain(true);
                }
            }
        }

        private void scheduleHwReset(long epoch, long gen) {
            scheduleHwReset(epoch, gen, null);
        }

        private void scheduleHwReset(long epoch, long gen, Long resetWriteSeq) {
            cancelScheduledHw();
            queuedHwReset = true;
            queuedHwResetSeq = hwOpInFlight ? null : resetWriteSeq;
            queuedHwValue = null;
            queuedHwEpoch = epoch;
            queuedHwGen = gen;
            pumpHwOnMain();
        }

        private void pumpHwOnMain() {
            if (hwOpInFlight) return;
            if (!isHwEligibleCached()) {
                queuedHwValue = null;
                queuedHwReset = false;
                queuedHwResetSeq = null;
                return;
            }
            if (queuedHwReset || pendingHwReset) {
                if (!prefsLoaded) {
                    queuedHwReset = false;
                    queuedHwResetSeq = null;
                    queuedHwValue = null;
                    retryPrefsLoadIfNeeded();
                    return;
                }
                final long epoch = queuedHwReset ? queuedHwEpoch : serviceEpoch;
                final long gen = queuedHwReset ? queuedHwGen : commandGen;
                final long resetSeq;
                if (queuedHwReset && queuedHwResetSeq != null) {
                    resetSeq = queuedHwResetSeq;
                } else {
                    synchronized (prefsLock) {
                        resetSeq = ++hwWriteSeq;
                    }
                }
                queuedHwReset = false;
                queuedHwResetSeq = null;
                queuedHwValue = null;
                hwOpInFlight = true;
                try {
                    worker.execute(() -> {
                        TvdClient.Result res = hw.reset();
                        main.post(() -> {
                            hwOpInFlight = false;
                            if (epoch == serviceEpoch && gen == commandGen) {
                                if (res != null && res.ok) {
                                    pendingHwReset = false;
                                    hwWritePendingRecovery = false;
                                    hwMayBeAdjusted = false;
                                    systemValue = null;
                                    hwStatus = isHwEligibleCached() ? BrightnessPolicy.Hardware.IDLE
                                            : BrightnessPolicy.Hardware.UNAVAILABLE;
                                    persistClearHwAsync(resetSeq);
                                } else if (res != null && res.code == 403 && !hwMayBeAdjusted) {
                                    pendingHwReset = false;
                                    hwWritePendingRecovery = false;
                                    hwStatus = BrightnessPolicy.Hardware.DENIED;
                                } else {
                                    hwMayBeAdjusted = true;
                                    hwStatus = BrightnessPolicy.Hardware.UNCERTAIN;
                                }
                                reconcileOnMain(true);
                            }
                            if (queuedHwReset || queuedHwValue != null) pumpHwOnMain();
                        });
                    });
                } catch (Throwable ignored) {
                    hwOpInFlight = false;
                    if (epoch == serviceEpoch && gen == commandGen) {
                        hwStatus = BrightnessPolicy.Hardware.UNCERTAIN;
                        reconcileOnMain(true);
                    }
                }
                return;
            }
            if (queuedHwValue != null) {
                final int targetByte = queuedHwValue;
                final long epoch = queuedHwEpoch;
                final long gen = queuedHwGen;
                if (targetByte == 255 && !prefsLoaded) {
                    queuedHwValue = null;
                    hwWritePendingRecovery = true;
                    retryPrefsLoadIfNeeded();
                    return;
                }
                queuedHwValue = null;
                // Skip duplicate write if already verified at the exact same floor target.
                int targetH = BrightnessPolicy.hardwareLevel(targetByte);
                if (hwStatus == BrightnessPolicy.Hardware.WRITTEN
                        && systemValue != null && systemValue == targetH) {
                    if (epoch == serviceEpoch && gen == commandGen) {
                        hwWritePendingRecovery = false;
                    }
                    return;
                }
                final boolean needMark = !hwMayBeAdjusted;
                hwOpInFlight = true;
                try {
                    worker.execute(() -> {
                        // Persist pending hardware marker BEFORE first system write. Do not write if save fails.
                        if (needMark) {
                            boolean marked;
                            synchronized (prefsCommitLock) {
                                final boolean alreadyMarked;
                                final int snapP;
                                final boolean snapAtt;
                                final boolean snapGr;
                                final long snapSeq;
                                synchronized (prefsLock) {
                                    alreadyMarked = diskHwPending;
                                    snapP = latestPrefPercent;
                                    snapAtt = latestPrefAttempted || grantAttempted || diskGrantAttempted;
                                    snapGr = latestPrefGranted;
                                    snapSeq = prefSnapshotSeq;
                                    hwWriteSeq++;
                                }
                                if (alreadyMarked) {
                                    marked = true;
                                } else {
                                    marked = prefs.save(snapP, true, snapAtt, snapGr);
                                    if (marked) {
                                        synchronized (prefsLock) {
                                            diskHwPending = true;
                                            if (snapAtt) diskGrantAttempted = true;
                                            if (snapSeq > prefCommitSeq) prefCommitSeq = snapSeq;
                                        }
                                    }
                                }
                            }
                            if (!marked) {
                                main.post(() -> {
                                    hwOpInFlight = false;
                                    storageFailed = true;
                                    if (epoch == serviceEpoch && gen == commandGen) {
                                        hwWritePendingRecovery = false;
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
                            boolean uncertainRes = res != null && (res.uncertain
                                    || (res.code == 503 && TvdClient.isUncertainErrorBody(res.body)));
                            if (res != null && res.ok) {
                                hwMayBeAdjusted = true;
                                if (gen == commandGen) {
                                    hwWritePendingRecovery = false;
                                    Integer parsedSys = parseVerifiedSystemValue(targetByte, res.body);
                                    if (parsedSys != null) {
                                        hwStatus = BrightnessPolicy.Hardware.WRITTEN;
                                        systemValue = parsedSys;
                                    } else {
                                        hwStatus = BrightnessPolicy.Hardware.UNCERTAIN;
                                        systemValue = null;
                                    }
                                }
                            } else if (uncertainRes) {
                                hwMayBeAdjusted = true;
                                if (gen == commandGen) {
                                    hwWritePendingRecovery = false;
                                    systemValue = null;
                                    hwStatus = BrightnessPolicy.Hardware.UNCERTAIN;
                                }
                            } else if (gen == commandGen) {
                                hwWritePendingRecovery = false;
                                systemValue = null;
                                if (hwMayBeAdjusted) {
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
                } catch (Throwable ignored) {
                    hwOpInFlight = false;
                    if (epoch == serviceEpoch && gen == commandGen) {
                        systemValue = null;
                        hwStatus = hwMayBeAdjusted ? BrightnessPolicy.Hardware.UNCERTAIN
                                : BrightnessPolicy.Hardware.UNAVAILABLE;
                        reconcileOnMain(true);
                    }
                }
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

    static Worker createExecutorWorker(ScheduledExecutorService exec, Consumer<String> warnLog) {
        return new Worker() {
            @Override public void execute(Runnable r) {
                try {
                    exec.execute(r);
                } catch (RuntimeException e) {
                    if (warnLog != null) {
                        warnLog.accept("Worker task rejected: " + e.getClass().getSimpleName());
                    }
                    throw e;
                }
            }
            @Override public Object schedule(Runnable r, long delayMs) {
                try {
                    return exec.schedule(r, delayMs, TimeUnit.MILLISECONDS);
                } catch (RuntimeException e) {
                    if (warnLog != null) {
                        warnLog.accept("Scheduled worker task rejected: " + e.getClass().getSimpleName());
                    }
                    return null;
                }
            }
            @Override public void cancel(Object handle) {
                if (handle instanceof ScheduledFuture<?> f) f.cancel(false);
            }
        };
    }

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
                    boolean committed = sp.edit()
                            .putInt("percent", BrightnessPolicy.clampPercent(percent))
                            .putBoolean("hardwareMayBeAdjusted", hwPending)
                            .putBoolean("overlayGrantAttempted", attempted)
                            .putBoolean("overlayEverGranted", granted)
                            .commit();
                    if (!committed) {
                        Log.w("BrightnessEngine", "Failed to persist brightness preferences");
                    }
                    return committed;
                } catch (Throwable t) {
                    Log.w("BrightnessEngine", "Brightness preferences write error: " + t.getClass().getSimpleName());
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
        Worker worker = createExecutorWorker(workerExec, msg -> Log.w("BrightnessEngine", msg));
        HardwarePort hw = new HardwarePort() {
            @Override public boolean isCapableCached() {
                TvdClient c = tvdClient;
                return c != null && c.hasBrightnessV1Cached();
            }
            @Override public boolean probeCapable() {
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
        coordinator = new Coordinator(SystemClock::uptimeMillis, prefs, main, worker, hw, sink,
                java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 12),
                msg -> Log.w("BrightnessEngine", msg));
        coordinator.start();
    }

    void bindServer(TvdClient client, boolean hybrid) {
        bindServer(client, hybrid, null);
    }

    void bindServer(TvdClient client, boolean hybrid, BindGuard guard) {
        coordinator.bindServer(client, hybrid, guard, () -> this.tvdClient = client);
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

    boolean hasHardwareOwnership() {
        return coordinator.hasHardwareOwnership();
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
