package com.rox.controller.tv;

import org.junit.Test;

import java.util.HashSet;
import java.util.LinkedList;
import java.util.Queue;
import java.util.Set;

import static org.junit.Assert.*;

public class FocusGraphTest {
    @Test public void raggedRowsClampVerticallyAndNeverWrap() {
        // Quick settings matrix (14 cells): [2, 2, 1, 1, 1, 1, 1, 2, 1, 2]
        // 0:wifi 1:bt 2:inputs 3:power 4:volume 5:brightness 6:appearance 7:receive 8:watchdog 9:next 10:timer 11:history 12:pair 13:all
        int[] quick = {2, 2, 1, 1, 1, 1, 1, 2, 1, 2};
        assertEquals(0, FocusGraph.neighbor(quick, 0, FocusGraph.LEFT));
        assertEquals(1, FocusGraph.neighbor(quick, 0, FocusGraph.RIGHT));
        assertEquals(1, FocusGraph.neighbor(quick, 1, FocusGraph.RIGHT));
        assertEquals(0, FocusGraph.neighbor(quick, 0, FocusGraph.UP));
        // From row 1 col 1 (index 3) DOWN to volume (index 4)
        assertEquals(4, FocusGraph.neighbor(quick, 3, FocusGraph.DOWN));
        // Exact links for 4 (volume), 5 (brightness), 6 (appearance)
        assertEquals(2, FocusGraph.neighbor(quick, 4, FocusGraph.UP));
        assertEquals(5, FocusGraph.neighbor(quick, 4, FocusGraph.DOWN));
        assertEquals(4, FocusGraph.neighbor(quick, 4, FocusGraph.LEFT));
        assertEquals(4, FocusGraph.neighbor(quick, 4, FocusGraph.RIGHT));
        assertEquals(4, FocusGraph.neighbor(quick, 5, FocusGraph.UP));
        assertEquals(6, FocusGraph.neighbor(quick, 5, FocusGraph.DOWN));
        assertEquals(5, FocusGraph.neighbor(quick, 5, FocusGraph.LEFT));
        assertEquals(5, FocusGraph.neighbor(quick, 5, FocusGraph.RIGHT));
        assertEquals(5, FocusGraph.neighbor(quick, 6, FocusGraph.UP));
        assertEquals(7, FocusGraph.neighbor(quick, 6, FocusGraph.DOWN));
        assertEquals(6, FocusGraph.neighbor(quick, 6, FocusGraph.LEFT));
        assertEquals(6, FocusGraph.neighbor(quick, 6, FocusGraph.RIGHT));
        // From watchdog (index 8) DOWN to pair row (index 9)
        assertEquals(9, FocusGraph.neighbor(quick, 8, FocusGraph.DOWN));
        // Bottom row (12: pair_phone, 13: all_settings)
        assertEquals(12, FocusGraph.neighbor(quick, 12, FocusGraph.DOWN));
        assertEquals(11, FocusGraph.neighbor(quick, 12, FocusGraph.UP));
        assertEquals(13, FocusGraph.neighbor(quick, 12, FocusGraph.RIGHT));
        assertEquals(13, FocusGraph.neighbor(quick, 13, FocusGraph.DOWN));
        assertEquals(12, FocusGraph.neighbor(quick, 13, FocusGraph.LEFT));

        // Verify all 14 nodes reachable from initial index 0.
        int total = 0;
        for (int w : quick) total += w;
        assertEquals(14, total);
        Set<Integer> seen = new HashSet<>();
        Queue<Integer> q = new LinkedList<>();
        q.add(0);
        seen.add(0);
        while (!q.isEmpty()) {
            int cur = q.poll();
            for (int d : new int[]{FocusGraph.LEFT, FocusGraph.RIGHT, FocusGraph.UP, FocusGraph.DOWN}) {
                int nxt = FocusGraph.neighbor(quick, cur, d);
                if (seen.add(nxt)) q.add(nxt);
            }
        }
        assertEquals(total, seen.size());
    }

    @Test public void localSendOfferAndSingleButtonSelfLinks() {
        // [Save to] above [Decline, Accept]
        int[] offer = {1, 2};
        assertEquals(0, FocusGraph.neighbor(offer, 1, FocusGraph.UP));
        assertEquals(0, FocusGraph.neighbor(offer, 2, FocusGraph.UP));
        assertEquals(1, FocusGraph.neighbor(offer, 0, FocusGraph.DOWN));
        assertEquals(1, FocusGraph.neighbor(offer, 1, FocusGraph.LEFT));
        assertEquals(2, FocusGraph.neighbor(offer, 1, FocusGraph.RIGHT));
        assertEquals(2, FocusGraph.neighbor(offer, 2, FocusGraph.RIGHT));

        int[] single = {1};
        for (int d : new int[]{FocusGraph.LEFT, FocusGraph.RIGHT, FocusGraph.UP, FocusGraph.DOWN}) {
            assertEquals(0, FocusGraph.neighbor(single, 0, d));
        }
    }

    @Test public void restoreByKeyHandlesThemeShrinkAndMissingKeys() {
        String[] m3 = {"ui_style", "theme_mode", "wallpaper_mode", "screensaver_timeout_sec"};
        assertEquals(2, FocusGraph.restore(m3, "wallpaper_mode", 0));
        assertEquals(1, FocusGraph.restore(m3, "glass_finish", 1));
        assertEquals(0, FocusGraph.restore(m3, "removed", -5));
        assertEquals(3, FocusGraph.restore(m3, "removed", 99));
        assertEquals(-1, FocusGraph.restore(new String[0], "any", 0));
    }

    @Test public void pressGatingAndAllBackRoutesFinite() {
        assertTrue(FocusGraph.acceptPress(true, 0));
        assertFalse(FocusGraph.acceptPress(true, 1));
        assertFalse(FocusGraph.acceptPress(false, 0));

        assertEquals(FocusGraph.BackAction.RETURN_TO_APPEARANCE_ROW, FocusGraph.back(FocusGraph.Surface.TRAY_APPEARANCE));
        assertEquals(FocusGraph.BackAction.CLOSE_TRAY, FocusGraph.back(FocusGraph.Surface.TRAY_QUICK));
        assertEquals(FocusGraph.BackAction.CLOSE_INPUTS, FocusGraph.back(FocusGraph.Surface.INPUTS_MENU));
        assertEquals(FocusGraph.BackAction.DECLINE, FocusGraph.back(FocusGraph.Surface.PAIRING_PROMPT));
        assertEquals(FocusGraph.BackAction.DECLINE, FocusGraph.back(FocusGraph.Surface.LOCALSEND_OFFER));
        assertEquals(FocusGraph.BackAction.DISMISS_QR, FocusGraph.back(FocusGraph.Surface.QR_DIALOG));
        assertEquals(FocusGraph.BackAction.STOP_RECEIVE, FocusGraph.back(FocusGraph.Surface.LOCALSEND_WAITING));
        assertEquals(FocusGraph.BackAction.STOP_RECEIVE, FocusGraph.back(FocusGraph.Surface.LOCALSEND_BUSY));
        assertEquals(FocusGraph.BackAction.STOP_RECEIVE, FocusGraph.back(FocusGraph.Surface.LOCALSEND_DONE));
        assertEquals(FocusGraph.BackAction.WAKE, FocusGraph.back(FocusGraph.Surface.AMBIENT_SCREENSAVER));
        assertEquals(FocusGraph.BackAction.RETURN_TO_DOCK, FocusGraph.back(FocusGraph.Surface.HOME_GRID));
        assertEquals(FocusGraph.BackAction.STAY, FocusGraph.back(FocusGraph.Surface.HOME_DOCK));
    }
}
