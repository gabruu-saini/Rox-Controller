package com.rox.controller.tv;

import org.junit.Test;

import static org.junit.Assert.*;

public class HomeWatchdogTest {
    private static final class MemStore implements HomeWatchdog.Store {
        boolean value;
        boolean failWrite;

        @Override public boolean read() { return value; }
        @Override public boolean write(boolean on) {
            if (failWrite) return false;
            value = on;
            return true;
        }
    }

    private static final class FakeBridge implements HomeWatchdog.Bridge {
        TvdClient.Result getResp = TvdClient.Result.unhandled();
        TvdClient.Result setResp = TvdClient.Result.unhandled();
        int setCalls;
        Boolean lastSet;

        @Override public TvdClient.Result get() { return getResp; }
        @Override public TvdClient.Result set(boolean on) {
            setCalls++;
            lastSet = on;
            return setResp;
        }
    }

    @Test public void oldOrAbsentDaemonReturnsFallbackAndRefusesEnableWithoutPersisting() throws Exception {
        MemStore store = new MemStore();
        FakeBridge bridge = new FakeBridge();
        HomeWatchdog wd = new HomeWatchdog(store, bridge);

        HomeWatchdog.Reply st = wd.status();
        assertEquals(200, st.code);
        assertEquals("tvd_unavailable_fallback", st.body.getString("status"));
        assertFalse(st.body.getBoolean("enabled"));

        HomeWatchdog.Reply en = wd.setEnabled(true);
        assertEquals(503, en.code);
        assertEquals("tvd_unavailable_fallback", en.body.getString("error"));
        assertFalse(store.value);
        assertEquals(0, bridge.setCalls);
    }

    @Test public void offlineRevocationAlwaysSucceedsLocally() throws Exception {
        MemStore store = new MemStore();
        store.value = true;
        FakeBridge bridge = new FakeBridge();
        HomeWatchdog wd = new HomeWatchdog(store, bridge);

        HomeWatchdog.Reply off = wd.setEnabled(false);
        assertEquals(200, off.code);
        assertFalse(store.value);
        assertFalse(off.body.getBoolean("enabled"));
        assertEquals("tvd_unavailable_fallback", off.body.getString("status"));
    }

    @Test public void failedStoreWriteReturns500WithoutCallingBridge() throws Exception {
        MemStore store = new MemStore();
        store.failWrite = true;
        FakeBridge bridge = new FakeBridge();
        bridge.getResp = new TvdClient.Result(true, true, 200,
                "{\"ok\":true,\"enabled\":false,\"active\":false,\"status\":\"off\",\"last_result\":\"never\",\"home\":\"unknown\",\"auto_start\":\"unknown\"}");
        HomeWatchdog wd = new HomeWatchdog(store, bridge);

        HomeWatchdog.Reply en = wd.setEnabled(true);
        assertEquals(500, en.code);
        assertEquals("save_failed", en.body.getString("error"));
        assertEquals(0, bridge.setCalls);
    }

    @Test public void enableSuccessLostReplyAndDrainingDisableHandled() throws Exception {
        MemStore store = new MemStore();
        FakeBridge bridge = new FakeBridge();
        bridge.getResp = new TvdClient.Result(true, true, 200,
                "{\"ok\":true,\"enabled\":false,\"active\":false,\"status\":\"off\",\"last_result\":\"never\",\"home\":\"unknown\",\"auto_start\":\"unknown\"}");
        bridge.setResp = new TvdClient.Result(true, true, 200,
                "{\"ok\":true,\"enabled\":true,\"active\":true,\"status\":\"active\",\"last_check\":1234,\"restores_count\":1,\"last_result\":\"home_restored\",\"home\":\"ok\",\"auto_start\":\"unsupported\"}");
        HomeWatchdog wd = new HomeWatchdog(store, bridge);

        HomeWatchdog.Reply on = wd.setEnabled(true);
        assertEquals(200, on.code);
        assertTrue(store.value);
        assertTrue(on.body.getBoolean("active"));
        assertEquals("home_restored", on.body.getString("last_result"));

        // Lost reply after persistence -> sync_pending 503.
        bridge.setResp = TvdClient.Result.unhandled();
        HomeWatchdog.Reply lost = wd.setEnabled(true);
        assertEquals(503, lost.code);
        assertEquals("sync_pending", lost.body.getString("status"));

        // Draining OFF -> sync_pending 503 until reaped.
        bridge.setResp = new TvdClient.Result(true, true, 200,
                "{\"ok\":true,\"enabled\":false,\"active\":false,\"status\":\"sync_pending\"}");
        HomeWatchdog.Reply drain = wd.setEnabled(false);
        assertEquals(503, drain.code);
        assertFalse(store.value);
        assertEquals("sync_pending", drain.body.getString("status"));
    }

    @Test public void reconcileOnlySendsOnLiveMismatchAndSharedIsIdentityChecked() {
        MemStore store = new MemStore();
        store.value = true;
        FakeBridge bridge = new FakeBridge();
        bridge.getResp = new TvdClient.Result(true, true, 200, "{\"ok\":true,\"enabled\":true,\"active\":true,\"status\":\"active\"}");
        HomeWatchdog wd = new HomeWatchdog(store, bridge);
        wd.reconcile();
        assertEquals(0, bridge.setCalls);

        bridge.getResp = new TvdClient.Result(true, true, 200, "{\"ok\":true,\"enabled\":false,\"active\":false,\"status\":\"off\"}");
        wd.reconcile();
        assertEquals(1, bridge.setCalls);
        assertEquals(Boolean.TRUE, bridge.lastSet);

        HomeWatchdog other = new HomeWatchdog(store, bridge);
        HomeWatchdog.installShared(wd);
        assertSame(wd, HomeWatchdog.shared());
        HomeWatchdog.clearShared(other);
        assertSame(wd, HomeWatchdog.shared());
        HomeWatchdog.clearShared(wd);
        assertNull(HomeWatchdog.shared());
    }
}
