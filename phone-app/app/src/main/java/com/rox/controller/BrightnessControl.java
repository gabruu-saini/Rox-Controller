package com.rox.controller;

import org.json.JSONObject;

import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;

/**
 * Shared phone-side TV brightness state machine with strict snapshot validation, 120 ms throttle,
 * single in-flight + latest-only pending queue, peer-generation guards, and truthful feedback.
 * Zero Android dependencies so it runs directly on the host JVM.
 */
final class BrightnessControl {
    static final long THROTTLE_MS = 120L;
    static final long STALE_GET_MS = 3_000L;
    static final int MAX_DIM_ALPHA = 191;
    static final int MAX_RETIRED_EPOCHS = 64;

    private static final Set<String> VALID_SCOPES = new HashSet<>();
    private static final Set<String> VALID_HW = new HashSet<>();
    static {
        VALID_SCOPES.add("overlay");
        VALID_SCOPES.add("launcher");
        VALID_SCOPES.add("deferred");
        VALID_SCOPES.add("off");
        VALID_HW.add("idle");
        VALID_HW.add("pending");
        VALID_HW.add("written");
        VALID_HW.add("unavailable");
        VALID_HW.add("denied");
        VALID_HW.add("failed");
        VALID_HW.add("uncertain");
    }

    static final class Snapshot {
        final int percent;
        final int value;
        final int dimAlpha;
        final String scope;
        final String hardware;
        final Integer systemValue;
        final long revision;
        final String epoch;

        Snapshot(int percent, int value, int dimAlpha, String scope,
                 String hardware, Integer systemValue, long revision) {
            this(percent, value, dimAlpha, scope, hardware, systemValue, revision, null);
        }

        Snapshot(int percent, int value, int dimAlpha, String scope,
                 String hardware, Integer systemValue, long revision, String epoch) {
            this.percent = percent;
            this.value = value;
            this.dimAlpha = dimAlpha;
            this.scope = scope;
            this.hardware = hardware;
            this.systemValue = systemValue;
            this.revision = revision;
            this.epoch = (epoch == null || epoch.isEmpty()) ? null : epoch;
        }
    }

    interface Clock {
        long nowMs();
    }

    interface Scheduler {
        void postDelayed(Runnable task, long delayMs);
        void remove(Runnable task);
    }

    interface Callback {
        void onComplete(int httpCode, JSONObject json, String error);
    }

    interface Transport {
        boolean isPaired();
        String peerKey();
        boolean get(Callback cb);
        boolean setPercent(int percent, Callback cb);
        boolean reset(Callback cb);
    }

    interface Observer {
        void onState(int percent, boolean known, String scope, String hardware, boolean sending);
        void onFeedback(String message, boolean isError);
        void onUnauth();
    }

    private final Clock clock;
    private final Scheduler scheduler;
    private final Transport transport;
    private final CopyOnWriteArraySet<Observer> observers = new CopyOnWriteArraySet<>();

    private final Runnable flushTask = this::pump;

    private String peerKey = "";
    private long sessionGen = 1L;
    private boolean known;
    private int confirmedPercent = 100;
    private int displayPercent = 100;
    private String confirmedScope = "off";
    private String confirmedHw = "unavailable";
    private long lastRevision = -1L;
    private String lastEpoch;
    private final LinkedHashMap<String, Boolean> retiredEpochs = new LinkedHashMap<>();
    private long confirmedSeq;
    private long lastConfirmedAtMs = -1L;
    private long lastSendAtMs = -10_000L;

    private boolean dragging;
    private boolean inFlight;
    private Integer pendingPercent;
    private boolean pendingReset;
    private boolean feedbackSentForGesture;
    private boolean unsupported;

    BrightnessControl(Clock clock, Scheduler scheduler, Transport transport) {
        this.clock = clock;
        this.scheduler = scheduler;
        this.transport = transport;
    }

    void addObserver(Observer o) {
        if (o == null) return;
        observers.add(o);
        o.onState(displayPercent, known, confirmedScope, confirmedHw, inFlight || pendingPercent != null || pendingReset);
    }

    void removeObserver(Observer o) {
        if (o != null) observers.remove(o);
    }

    boolean isKnown() { return known; }
    int percent() { return displayPercent; }
    int confirmedPercent() { return confirmedPercent; }
    String scope() { return confirmedScope; }
    String hardware() { return confirmedHw; }
    boolean isUnsupported() { return unsupported; }

    static int clampPercent(int p) {
        return Math.max(0, Math.min(100, p));
    }

    /** Strictly parses a TV brightnessState JSON object; rejects out-of-range alpha or impossible states. */
    static Snapshot parseSnapshot(JSONObject o) {
        if (o == null || !Boolean.TRUE.equals(o.opt("ok"))) return null;
        Integer p = strictInt(o.opt("percent"), 0, 100);
        Integer v = strictInt(o.opt("value"), 0, 255);
        Integer a = strictInt(o.opt("dimAlpha"), 0, MAX_DIM_ALPHA);
        Long rev = strictLong(o.opt("revision"), 0L);
        Object scRaw = o.opt("scope");
        Object hwRaw = o.opt("hardware");
        if (p == null || v == null || a == null || rev == null
                || !(scRaw instanceof String) || !(hwRaw instanceof String)) {
            return null;
        }
        int expectedV = (255 * p + 50) / 100;
        if (v != expectedV) return null;
        String sc = (String) scRaw;
        String hw = (String) hwRaw;
        if (!VALID_SCOPES.contains(sc) || !VALID_HW.contains(hw)) return null;
        int expectedHwLevel = 128 + (v / 2);
        int expectedHybAlpha = Math.max(0, Math.min(127, 255 - expectedHwLevel));
        int expectedLawAlpha = Math.max(0, Math.min(MAX_DIM_ALPHA, (MAX_DIM_ALPHA * (100 - p) + 50) / 100));
        // Sanity check bounds and scope/alpha profile consistency.
        if (p == 100) {
            if (a != 0 || !"off".equals(sc)) return null;
        } else {
            if ("off".equals(sc)) return null;
            if ("overlay".equals(sc)) {
                if (a > 127 || a > expectedHybAlpha) return null;
            } else if (a <= 0 || (a != expectedHybAlpha && a != expectedLawAlpha)) {
                return null;
            }
        }
        Object sysRaw = o.opt("systemValue");
        Integer sysVal = null;
        if ("written".equals(hw)) {
            sysVal = strictInt(sysRaw, 128, 255);
            if (sysVal == null || sysVal != expectedHwLevel) return null;
        } else if (sysRaw != null && !JSONObject.NULL.equals(sysRaw)) {
            return null;
        }
        String epoch = null;
        Object epRaw = o.opt("epoch");
        if (epRaw instanceof String epStr && !epStr.isEmpty() && epStr.length() <= 32
                && epStr.matches("[A-Za-z0-9_-]+")) {
            epoch = epStr;
        }
        return new Snapshot(p, v, a, sc, hw, sysVal, rev, epoch);
    }

    private static Integer strictInt(Object raw, int min, int max) {
        if (!(raw instanceof Integer || raw instanceof Long)) return null;
        long val = ((Number) raw).longValue();
        if (val < min || val > max) return null;
        return (int) val;
    }

    private static Long strictLong(Object raw, long min) {
        if (!(raw instanceof Integer || raw instanceof Long)) return null;
        long val = ((Number) raw).longValue();
        return val < min ? null : val;
    }

    private boolean ensurePeerCurrent() {
        String nowPeer = transport.isPaired() ? safe(transport.peerKey()) : "";
        if (!nowPeer.equals(peerKey)) {
            resetSessionState(nowPeer);
            return false;
        }
        return true;
    }

    private void resetSessionState(String newPeer) {
        sessionGen++;
        scheduler.remove(flushTask);
        peerKey = newPeer;
        known = false;
        confirmedPercent = 100;
        displayPercent = 100;
        confirmedScope = "off";
        confirmedHw = "unavailable";
        lastRevision = -1L;
        lastEpoch = null;
        retiredEpochs.clear();
        confirmedSeq = 0L;
        lastConfirmedAtMs = -1L;
        dragging = false;
        inFlight = false;
        pendingPercent = null;
        pendingReset = false;
        feedbackSentForGesture = false;
        unsupported = false;
        emitState();
    }

    void clearPeer() {
        resetSessionState("");
    }

    void seedFromSnapshotJson(JSONObject snapObj) {
        ensurePeerCurrent();
        if (!transport.isPaired() || dragging || inFlight || pendingPercent != null || pendingReset) return;
        Snapshot s = parseSnapshot(snapObj);
        if (s == null) return;
        applyConfirmedSnapshot(s, false, false, confirmedSeq);
    }

    void refreshIfStale() {
        ensurePeerCurrent();
        if (!transport.isPaired() || dragging || inFlight || pendingPercent != null || pendingReset) return;
        long now = clock.nowMs();
        if (known && lastConfirmedAtMs >= 0 && (now - lastConfirmedAtMs) < STALE_GET_MS) return;
        final long gen = sessionGen;
        final String expectedPeer = peerKey;
        final long startConfirmedSeq = confirmedSeq;
        inFlight = true;
        emitState();
        boolean submitted = transport.get((code, json, err) -> {
            if (!isCallbackCurrent(gen, expectedPeer)) return;
            finishGetOrMutate(true, false, code, json, startConfirmedSeq);
        });
        if (!submitted) {
            inFlight = false;
            if (pendingPercent != null || pendingReset) {
                drainPendingAfterCompletion();
            } else {
                emitState();
            }
        }
    }

    void onUserStartDrag() {
        ensurePeerCurrent();
        dragging = true;
        feedbackSentForGesture = false;
    }

    void onUserProgress(int rawPercent) {
        ensurePeerCurrent();
        int p = clampPercent(rawPercent);
        displayPercent = p;
        emitState();
        if (!transport.isPaired()) {
            notifyFailureOnce("TV unreachable");
            return;
        }
        queuePercent(p, false);
    }

    void onUserStopDrag(int rawPercent) {
        ensurePeerCurrent();
        dragging = false;
        int p = clampPercent(rawPercent);
        displayPercent = p;
        emitState();
        if (!transport.isPaired()) {
            notifyFailureOnce("TV unreachable");
            return;
        }
        queuePercent(p, true);
    }

    /** Keyboard/TalkBack adjustments work without a touch-stop event using a 120 ms trailing flush. */
    void onUserKeyOrA11yChange(int rawPercent) {
        ensurePeerCurrent();
        feedbackSentForGesture = false;
        int p = clampPercent(rawPercent);
        displayPercent = p;
        emitState();
        if (!transport.isPaired()) {
            notifyFailureOnce("TV unreachable");
            return;
        }
        queuePercent(p, false);
    }

    void reset() {
        ensurePeerCurrent();
        feedbackSentForGesture = false;
        if (!transport.isPaired()) {
            notifyFailureOnce("TV unreachable");
            return;
        }
        dragging = false;
        pendingPercent = null;
        pendingReset = true;
        displayPercent = 100;
        scheduler.remove(flushTask);
        emitState();
        if (!inFlight) pump();
    }

    void onPauseOrTabExit() {
        ensurePeerCurrent();
        scheduler.remove(flushTask);
        if (dragging) {
            dragging = false;
            if (transport.isPaired() && displayPercent != confirmedPercent) {
                pendingPercent = displayPercent;
                if (!inFlight) pump();
            } else if (!inFlight) {
                clearPending();
                displayPercent = confirmedPercent;
                emitState();
            }
        } else if (pendingPercent != null || pendingReset) {
            // Flush a scheduled keyboard/TalkBack trailing write, or clear if unpaired.
            if (transport.isPaired()) {
                if (!inFlight) pump();
            } else {
                clearPending();
                displayPercent = confirmedPercent;
                emitState();
            }
        }
    }

    private void queuePercent(int p, boolean immediate) {
        if (known && !inFlight && pendingPercent == null && !pendingReset && p == confirmedPercent) {
            return; // drop equal target
        }
        pendingReset = false;
        pendingPercent = p;
        scheduler.remove(flushTask);
        long elapsed = clock.nowMs() - lastSendAtMs;
        if (immediate || (!inFlight && elapsed >= THROTTLE_MS)) {
            pump();
        } else if (!inFlight) {
            long wait = Math.max(1L, THROTTLE_MS - elapsed);
            scheduler.postDelayed(flushTask, wait);
        }
    }

    private void pump() {
        if (inFlight || (!pendingReset && pendingPercent == null)) return;
        if (!transport.isPaired()) {
            pendingPercent = null;
            pendingReset = false;
            displayPercent = confirmedPercent;
            notifyFailureOnce("TV unreachable");
            emitState();
            return;
        }
        final long gen = sessionGen;
        final String expectedPeer = peerKey;
        final boolean doReset = pendingReset;
        final int targetP = pendingPercent == null ? confirmedPercent : pendingPercent;
        pendingReset = false;
        pendingPercent = null;
        inFlight = true;
        lastSendAtMs = clock.nowMs();
        emitState();

        final long startConfirmedSeq = confirmedSeq;
        Callback cb = (code, json, err) -> {
            if (!isCallbackCurrent(gen, expectedPeer)) return;
            finishGetOrMutate(false, doReset, code, json, startConfirmedSeq);
        };

        boolean submitted = doReset ? transport.reset(cb) : transport.setPercent(targetP, cb);
        if (!submitted) {
            inFlight = false;
            clearPending();
            displayPercent = confirmedPercent;
            notifyFailureOnce("TV unreachable");
            emitState();
        }
    }

    private void finishGetOrMutate(boolean isGet, boolean doReset, int code, JSONObject json, long startConfirmedSeq) {
        inFlight = false;
        if (code == 401) {
            clearPending();
            emitUnauth();
            return;
        }
        if (code == 404) {
            unsupported = true;
            boolean hadPending = pendingPercent != null || pendingReset;
            clearPending();
            displayPercent = confirmedPercent;
            if (!isGet || hadPending) {
                notifyFailureOnce("Update the TV launcher");
            }
            emitState();
            return;
        }
        if (!isGet && code == 409) {
            clearPending();
            displayPercent = confirmedPercent;
            notifyFailureOnce("Reset on TV");
            emitState();
            return;
        }
        Snapshot s = (code == 200) ? parseSnapshot(json) : null;
        if (s != null) {
            unsupported = false;
            boolean reportScope = !isGet && (doReset || (!dragging && pendingPercent == null && !pendingReset));
            applyConfirmedSnapshot(s, reportScope, !isGet, startConfirmedSeq);
        } else if (!isGet) {
            clearPending();
            displayPercent = confirmedPercent;
            notifyFailureOnce("TV unreachable");
            emitState();
        } else {
            emitState();
        }
        drainPendingAfterCompletion();
    }

    private void clearPending() {
        pendingPercent = null;
        pendingReset = false;
        scheduler.remove(flushTask);
    }

    private void drainPendingAfterCompletion() {
        if (!pendingReset && pendingPercent == null) return;
        if (pendingReset || !dragging) {
            pump();
        } else {
            long elapsed = clock.nowMs() - lastSendAtMs;
            if (elapsed >= THROTTLE_MS) pump();
            else scheduler.postDelayed(flushTask, THROTTLE_MS - elapsed);
        }
    }

    private void retireEpoch(String epoch) {
        if (epoch == null || epoch.isEmpty()) return;
        retiredEpochs.remove(epoch);
        retiredEpochs.put(epoch, Boolean.TRUE);
        while (retiredEpochs.size() > MAX_RETIRED_EPOCHS) {
            Iterator<String> it = retiredEpochs.keySet().iterator();
            if (!it.hasNext()) break;
            it.next();
            it.remove();
        }
    }

    int retiredEpochCount() {
        return retiredEpochs.size();
    }

    private void applyConfirmedSnapshot(Snapshot s, boolean reportScope, boolean authoritative, long startConfirmedSeq) {
        // Passive GET started before a newer confirmed mutation cannot roll state or epoch back.
        if (!authoritative && confirmedSeq != startConfirmedSeq) {
            return;
        }
        // Reject delayed snapshots from any retired previous-process epoch (e.g. A -> B -> delayed A).
        if (s.epoch != null && retiredEpochs.containsKey(s.epoch)) {
            return;
        }
        boolean epochChanged = s.epoch != null && lastEpoch != null && !s.epoch.equals(lastEpoch);
        if (!epochChanged && lastRevision >= 0 && s.revision < lastRevision) {
            boolean legacyRestart = (authoritative && (s.epoch == null || lastEpoch == null))
                    || (s.epoch == null && lastEpoch == null);
            if (!legacyRestart) return;
        }
        if (!authoritative && s.epoch == null && lastEpoch != null && s.revision < lastRevision) {
            return;
        }
        known = true;
        unsupported = false;
        if (epochChanged) {
            retireEpoch(lastEpoch);
        }
        if (s.epoch != null) lastEpoch = s.epoch;
        lastRevision = s.revision;
        confirmedSeq++;
        lastConfirmedAtMs = clock.nowMs();
        confirmedPercent = s.percent;
        confirmedScope = s.scope;
        confirmedHw = s.hardware;
        if (!dragging && pendingPercent == null && !pendingReset) {
            displayPercent = s.percent;
        }
        emitState();
        if (reportScope && s.percent < 100 && "deferred".equals(s.scope)) {
            emitFeedback("Applies on Rox Home", false);
        }
    }

    private boolean isCallbackCurrent(long gen, String expectedPeer) {
        if (gen != sessionGen) return false;
        if (!transport.isPaired() || !expectedPeer.equals(safe(transport.peerKey()))) {
            return false;
        }
        return true;
    }

    private void notifyFailureOnce(String msg) {
        if (feedbackSentForGesture) return;
        feedbackSentForGesture = true;
        emitFeedback(msg, true);
    }

    private void emitState() {
        boolean sending = inFlight || pendingPercent != null || pendingReset;
        for (Observer o : observers) {
            try { o.onState(displayPercent, known, confirmedScope, confirmedHw, sending); } catch (Throwable ignored) {}
        }
    }

    private void emitFeedback(String msg, boolean isError) {
        for (Observer o : observers) {
            try { o.onFeedback(msg, isError); } catch (Throwable ignored) {}
        }
    }

    private void emitUnauth() {
        for (Observer o : observers) {
            try { o.onUnauth(); } catch (Throwable ignored) {}
        }
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }
}
