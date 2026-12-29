package com.rox.controller;

import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

public class BrightnessControlTest {
    private static final class FakeScheduler implements BrightnessControl.Scheduler {
        final List<Runnable> pending = new ArrayList<>();
        @Override public void postDelayed(Runnable task, long delayMs) { pending.add(task); }
        @Override public void remove(Runnable task) { pending.remove(task); }
        void fireAll() {
            List<Runnable> copy = new ArrayList<>(pending);
            pending.clear();
            for (Runnable r : copy) r.run();
        }
    }

    private static final class FakeTransport implements BrightnessControl.Transport {
        boolean paired = true;
        String peer = "10.0.2.2|tok1";
        boolean reject;
        final List<String> calls = new ArrayList<>();
        final List<BrightnessControl.Callback> cbs = new ArrayList<>();

        @Override public boolean isPaired() { return paired; }
        @Override public String peerKey() { return peer; }
        @Override public boolean get(BrightnessControl.Callback cb) {
            if (reject) return false;
            calls.add("get");
            cbs.add(cb);
            return true;
        }
        @Override public boolean setPercent(int p, BrightnessControl.Callback cb) {
            if (reject) return false;
            calls.add("set:" + p);
            cbs.add(cb);
            return true;
        }
        @Override public boolean reset(BrightnessControl.Callback cb) {
            if (reject) return false;
            calls.add("reset");
            cbs.add(cb);
            return true;
        }
        void completeLast(int code, String body) throws Exception {
            BrightnessControl.Callback cb = cbs.remove(0);
            cb.onComplete(code, body == null ? null : new JSONObject(body), code == 0 ? "io" : "");
        }
    }

    private static String snap(int p, int v, int a, String scope, String hw, long rev) {
        return "{\"ok\":true,\"percent\":" + p + ",\"value\":" + v + ",\"dimAlpha\":" + a
                + ",\"scope\":\"" + scope + "\",\"hardware\":\"" + hw + "\",\"systemValue\":null,\"revision\":" + rev + "}";
    }

    @Test public void strictSnapshotParserRejectsAlphaAbove191AndImpossibleStates() throws Exception {
        assertNotNull(BrightnessControl.parseSnapshot(new JSONObject(snap(50, 128, 96, "launcher", "unavailable", 1))));
        assertNull(BrightnessControl.parseSnapshot(new JSONObject(snap(0, 0, 192, "launcher", "unavailable", 1))));
        assertNull(BrightnessControl.parseSnapshot(new JSONObject(snap(100, 255, 10, "off", "unavailable", 1))));
        assertNull(BrightnessControl.parseSnapshot(new JSONObject(snap(50, 128, 96, "off", "unavailable", 1))));
        // written requires valid systemValue 128..255 matching 128 + value/2
        assertNull(BrightnessControl.parseSnapshot(new JSONObject(snap(50, 128, 63, "overlay", "written", 1))));
        assertNull(BrightnessControl.parseSnapshot(new JSONObject(
                "{\"ok\":true,\"percent\":50,\"value\":128,\"dimAlpha\":63,\"scope\":\"overlay\",\"hardware\":\"written\",\"systemValue\":191,\"revision\":2}")));
        assertNotNull(BrightnessControl.parseSnapshot(new JSONObject(
                "{\"ok\":true,\"percent\":50,\"value\":128,\"dimAlpha\":63,\"scope\":\"overlay\",\"hardware\":\"written\",\"systemValue\":192,\"revision\":2}")));
        // M5: reject inconsistent percent/value pairs and impossible overlay/launcher alpha combos.
        assertNull(BrightnessControl.parseSnapshot(new JSONObject(snap(50, 100, 96, "launcher", "unavailable", 1))));
        assertNull(BrightnessControl.parseSnapshot(new JSONObject(snap(100, 255, 0, "launcher", "unavailable", 1))));
        assertNull(BrightnessControl.parseSnapshot(new JSONObject(snap(50, 128, 96, "overlay", "unavailable", 1))));
        assertNull(BrightnessControl.parseSnapshot(new JSONObject(snap(50, 128, 50, "launcher", "unavailable", 1))));
        assertNotNull(BrightnessControl.parseSnapshot(new JSONObject(snap(50, 128, 0, "overlay", "unavailable", 1))));
    }

    @Test public void throttles120msDropsDuplicateAndFlushesFinalValue() throws Exception {
        long[] now = {1000L};
        FakeScheduler sch = new FakeScheduler();
        FakeTransport tr = new FakeTransport();
        List<String> feedback = new ArrayList<>();
        boolean[] unauth = {false};
        BrightnessControl ctrl = new BrightnessControl(() -> now[0], sch, tr);
        ctrl.addObserver(new BrightnessControl.Observer() {
            @Override public void onState(int pct, boolean known, String scope, String hw, boolean sending) {}
            @Override public void onFeedback(String message, boolean isError) { feedback.add(message); }
            @Override public void onUnauth() { unauth[0] = true; }
        });

        ctrl.seedFromSnapshotJson(new JSONObject(snap(100, 255, 0, "off", "unavailable", 1)));
        assertTrue(ctrl.isKnown());
        assertEquals(100, ctrl.percent());

        // Drag sequence: first sends immediately, intermediate coalesced, stop flushes distinct final
        ctrl.onUserStartDrag();
        ctrl.onUserProgress(80);
        assertEquals(List.of("set:80"), tr.calls);
        ctrl.onUserProgress(70);
        ctrl.onUserProgress(60);
        assertEquals(1, tr.calls.size()); // still in flight

        tr.completeLast(200, snap(80, 204, 38, "launcher", "unavailable", 2));
        // Still within 120 ms throttle window while dragging
        assertEquals(1, tr.calls.size());
        assertEquals(1, sch.pending.size());

        now[0] += 120L;
        sch.fireAll();
        assertEquals(List.of("set:80", "set:60"), tr.calls);
        tr.completeLast(200, snap(60, 153, 76, "launcher", "unavailable", 3));

        // Stale poll with lower revision ignored
        ctrl.seedFromSnapshotJson(new JSONObject(snap(10, 26, 172, "launcher", "unavailable", 2)));
        assertEquals(60, ctrl.confirmedPercent());

        // Stop drag flushes distinct final immediately
        ctrl.onUserStopDrag(40);
        assertEquals(List.of("set:80", "set:60", "set:40"), tr.calls);
        tr.completeLast(200, snap(40, 102, 115, "deferred", "unavailable", 4));
        assertTrue(feedback.contains("Applies on Rox Home"));

        // Rejected executor submission after trailing flush unlocks cleanly with single error
        tr.reject = true;
        ctrl.onUserKeyOrA11yChange(20);
        assertEquals(20, ctrl.percent());
        assertEquals(1, sch.pending.size());
        now[0] += 120L;
        sch.fireAll();
        assertEquals(40, ctrl.percent());
        assertTrue(feedback.contains("TV unreachable"));

        // 401 triggers onUnauth
        tr.reject = false;
        ctrl.reset();
        tr.completeLast(401, "{\"ok\":false,\"error\":\"not paired\"}");
        assertTrue(unauth[0]);
    }

    @Test public void drainsQueuedDragAndResetImmediatelyAfterInFlightGet() throws Exception {
        long[] now = {2000L};
        FakeScheduler sch = new FakeScheduler();
        FakeTransport tr = new FakeTransport();
        BrightnessControl ctrl = new BrightnessControl(() -> now[0], sch, tr);

        // Queue drag during in-flight GET -> executes immediately when GET completes.
        ctrl.refreshIfStale();
        assertEquals(List.of("get"), tr.calls);
        ctrl.onUserStartDrag();
        ctrl.onUserProgress(60);
        assertEquals(1, tr.calls.size());
        tr.completeLast(200, snap(100, 255, 0, "off", "unavailable", 1));
        assertEquals(List.of("get", "set:60"), tr.calls);
        tr.completeLast(200, snap(60, 153, 76, "launcher", "unavailable", 2));
        ctrl.onUserStopDrag(60);

        // Advance past stale GET window, start GET, queue reset -> executes immediately on GET completion.
        now[0] += BrightnessControl.STALE_GET_MS + 10L;
        ctrl.refreshIfStale();
        assertEquals(List.of("get", "set:60", "get"), tr.calls);
        ctrl.reset();
        tr.completeLast(200, snap(60, 153, 76, "launcher", "unavailable", 3));
        assertEquals(List.of("get", "set:60", "get", "reset"), tr.calls);
        tr.completeLast(200, snap(100, 255, 0, "off", "unavailable", 4));
        assertEquals(100, ctrl.confirmedPercent());
    }

    @Test public void acceptsTvProcessRestartEpochAndHandlesPauseWithPendingKeyFlush() throws Exception {
        long[] now = {1000L};
        FakeScheduler sch = new FakeScheduler();
        FakeTransport tr = new FakeTransport();
        BrightnessControl ctrl = new BrightnessControl(() -> now[0], sch, tr);

        ctrl.seedFromSnapshotJson(new JSONObject(
                "{\"ok\":true,\"percent\":50,\"value\":128,\"dimAlpha\":96,\"scope\":\"launcher\",\"hardware\":\"unavailable\",\"systemValue\":null,\"revision\":10,\"epoch\":\"bootA\"}"));
        assertEquals(50, ctrl.confirmedPercent());
        // Same epoch, lower revision -> ignored.
        ctrl.seedFromSnapshotJson(new JSONObject(
                "{\"ok\":true,\"percent\":20,\"value\":51,\"dimAlpha\":153,\"scope\":\"launcher\",\"hardware\":\"unavailable\",\"systemValue\":null,\"revision\":2,\"epoch\":\"bootA\"}"));
        assertEquals(50, ctrl.confirmedPercent());
        // New epoch, lower revision (TV restarted) -> accepted immediately.
        ctrl.seedFromSnapshotJson(new JSONObject(
                "{\"ok\":true,\"percent\":80,\"value\":204,\"dimAlpha\":38,\"scope\":\"launcher\",\"hardware\":\"unavailable\",\"systemValue\":null,\"revision\":1,\"epoch\":\"bootB\"}"));
        assertEquals(80, ctrl.confirmedPercent());

        // M6: keyboard/a11y trailing flush on pause flushes safely instead of lingering orphaned.
        ctrl.onUserKeyOrA11yChange(70); // sends immediately
        assertEquals(List.of("set:70"), tr.calls);
        tr.completeLast(200, snap(70, 179, 57, "launcher", "unavailable", 2));
        ctrl.onUserKeyOrA11yChange(60); // within 120ms throttle -> scheduled
        assertEquals(1, sch.pending.size());
        ctrl.onPauseOrTabExit();
        assertTrue(sch.pending.isEmpty());
        assertEquals(List.of("set:70", "set:60"), tr.calls);
        tr.completeLast(200, snap(60, 153, 76, "launcher", "unavailable", 3));

        // Unpaired pause clears pending cleanly.
        ctrl.onUserKeyOrA11yChange(50);
        tr.paired = false;
        ctrl.onPauseOrTabExit();
        assertTrue(sch.pending.isEmpty());
    }

    @Test public void m5RejectsDelayedSnapshotFromRetiredPriorEpochAndBoundsHistory() throws Exception {
        long[] now = {1000L};
        FakeScheduler sch = new FakeScheduler();
        FakeTransport tr = new FakeTransport();
        BrightnessControl ctrl = new BrightnessControl(() -> now[0], sch, tr);

        // Epoch A (rev 10, 50%) -> Epoch B (rev 1, 80%) -> delayed Epoch A (rev 11, 20%) must stay at B!
        ctrl.seedFromSnapshotJson(new JSONObject(
                "{\"ok\":true,\"percent\":50,\"value\":128,\"dimAlpha\":96,\"scope\":\"launcher\",\"hardware\":\"unavailable\",\"systemValue\":null,\"revision\":10,\"epoch\":\"epochA\"}"));
        assertEquals(50, ctrl.confirmedPercent());

        ctrl.seedFromSnapshotJson(new JSONObject(
                "{\"ok\":true,\"percent\":80,\"value\":204,\"dimAlpha\":38,\"scope\":\"launcher\",\"hardware\":\"unavailable\",\"systemValue\":null,\"revision\":1,\"epoch\":\"epochB\"}"));
        assertEquals(80, ctrl.confirmedPercent());

        ctrl.seedFromSnapshotJson(new JSONObject(
                "{\"ok\":true,\"percent\":20,\"value\":51,\"dimAlpha\":153,\"scope\":\"launcher\",\"hardware\":\"unavailable\",\"systemValue\":null,\"revision\":11,\"epoch\":\"epochA\"}"));
        assertEquals("Delayed snapshot from retired epochA must be rejected", 80, ctrl.confirmedPercent());

        // Passive GET returning epoch-less lower revision while epochB is active must not roll back.
        now[0] += BrightnessControl.STALE_GET_MS + 10L;
        ctrl.refreshIfStale();
        tr.completeLast(200, snap(30, 77, 134, "launcher", "unavailable", 0));
        assertEquals(80, ctrl.confirmedPercent());

        // Passive GET returning delayed epochA must also be rejected.
        now[0] += BrightnessControl.STALE_GET_MS + 10L;
        ctrl.refreshIfStale();
        tr.completeLast(200,
                "{\"ok\":true,\"percent\":10,\"value\":26,\"dimAlpha\":172,\"scope\":\"launcher\",\"hardware\":\"unavailable\",\"systemValue\":null,\"revision\":99,\"epoch\":\"epochA\"}");
        assertEquals(80, ctrl.confirmedPercent());

        // Verify bounded retired epoch set (<= MAX_RETIRED_EPOCHS = 64).
        for (int i = 0; i < BrightnessControl.MAX_RETIRED_EPOCHS + 20; i++) {
            ctrl.seedFromSnapshotJson(new JSONObject(
                    "{\"ok\":true,\"percent\":70,\"value\":179,\"dimAlpha\":57,\"scope\":\"launcher\",\"hardware\":\"unavailable\",\"systemValue\":null,\"revision\":1,\"epoch\":\"ep" + i + "\"}"));
        }
        assertEquals(BrightnessControl.MAX_RETIRED_EPOCHS, ctrl.retiredEpochCount());
    }

    @Test public void m5EpochLessPassiveGetRejectedAndFirstIdentifiedEpochAdopted() throws Exception {
        long[] now = {1000L};
        FakeScheduler sch = new FakeScheduler();
        FakeTransport tr = new FakeTransport();
        BrightnessControl ctrl = new BrightnessControl(() -> now[0], sch, tr);

        // (a) Both active and incoming epochs absent -> lower-revision passive GET and seed rejected.
        ctrl.seedFromSnapshotJson(new JSONObject(snap(50, 128, 96, "launcher", "unavailable", 5)));
        assertEquals(50, ctrl.confirmedPercent());

        ctrl.seedFromSnapshotJson(new JSONObject(snap(20, 51, 153, "launcher", "unavailable", 2)));
        assertEquals("Epoch-less lower-revision seed must be rejected", 50, ctrl.confirmedPercent());

        now[0] += BrightnessControl.STALE_GET_MS + 10L;
        ctrl.refreshIfStale();
        tr.completeLast(200, snap(20, 51, 153, "launcher", "unavailable", 2));
        assertEquals("Epoch-less lower-revision passive GET must be rejected", 50, ctrl.confirmedPercent());

        // (b) Legacy epoch-less state -> first identified non-empty epoch with lower revision accepted.
        now[0] += BrightnessControl.STALE_GET_MS + 10L;
        ctrl.refreshIfStale();
        tr.completeLast(200,
                "{\"ok\":true,\"percent\":80,\"value\":204,\"dimAlpha\":38,\"scope\":\"launcher\",\"hardware\":\"unavailable\",\"systemValue\":null,\"revision\":1,\"epoch\":\"epochA\"}");
        assertEquals("First identified epoch must be adopted even with lower revision", 80, ctrl.confirmedPercent());

        // Same adopted epoch with lower revision rejected.
        ctrl.seedFromSnapshotJson(new JSONObject(
                "{\"ok\":true,\"percent\":30,\"value\":77,\"dimAlpha\":134,\"scope\":\"launcher\",\"hardware\":\"unavailable\",\"systemValue\":null,\"revision\":0,\"epoch\":\"epochA\"}"));
        assertEquals(80, ctrl.confirmedPercent());

        // (c) Established A -> B -> delayed A still rejected.
        ctrl.seedFromSnapshotJson(new JSONObject(
                "{\"ok\":true,\"percent\":60,\"value\":153,\"dimAlpha\":76,\"scope\":\"launcher\",\"hardware\":\"unavailable\",\"systemValue\":null,\"revision\":1,\"epoch\":\"epochB\"}"));
        assertEquals(60, ctrl.confirmedPercent());
        ctrl.seedFromSnapshotJson(new JSONObject(
                "{\"ok\":true,\"percent\":15,\"value\":38,\"dimAlpha\":162,\"scope\":\"launcher\",\"hardware\":\"unavailable\",\"systemValue\":null,\"revision\":9,\"epoch\":\"epochA\"}"));
        assertEquals("Delayed snapshot from retired epochA must remain rejected", 60, ctrl.confirmedPercent());
    }
}
