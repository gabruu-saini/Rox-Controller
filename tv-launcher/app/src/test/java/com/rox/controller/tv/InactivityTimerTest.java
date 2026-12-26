package com.rox.controller.tv;

import org.junit.Test;

import static org.junit.Assert.*;

public class InactivityTimerTest {
    private static final int BACK = 4, LEFT = 21, OK = 23, MEDIA_PLAY = 126;
    private final InactivityTimer timer = new InactivityTimer();

    @Test public void unstartedAndOffNeverArm() {
        assertFalse(timer.due(Long.MAX_VALUE));
        timer.resume(0, 10);
        timer.reset(1_000);
        assertEquals(0, timer.deadline());
        assertFalse(timer.due(Long.MAX_VALUE));
        assertFalse(timer.showing());
        assertFalse(timer.key(OK, false, false, 2_000));
    }

    @Test public void interactionMovesTheDeadlineAndExpiryFiresOnce() {
        for (int seconds : new int[]{120, 300, 600, 900}) {
            timer.resume(seconds, 0);
            timer.reset(1_000);
            long deadline = 1_000 + seconds * 1000L;
            assertEquals(deadline, timer.deadline());
            assertFalse(timer.due(deadline - 1));
            assertTrue(timer.due(deadline));
            assertTrue(timer.showing());
            assertEquals(0, timer.deadline());
            assertFalse(timer.due(deadline + 1));
        }
    }

    @Test public void anOrdinaryNavigationKeyResetsWithoutBeingConsumed() {
        timer.resume(120, 0);
        assertFalse(timer.key(LEFT, false, false, 119_000));
        assertFalse(timer.due(120_000));
        assertTrue(timer.due(239_000));
    }

    @Test public void wakeConsumesDownRepeatsAndUpButNotTheNextPress() {
        for (int code : new int[]{BACK, LEFT, OK, MEDIA_PLAY}) {
            timer.resume(120, 0);
            assertTrue(timer.due(120_000));
            assertTrue(timer.key(code, false, false, 120_001));
            assertFalse(timer.showing());
            assertEquals(240_001, timer.deadline());
            assertTrue(timer.key(code, false, true, 120_200));
            assertTrue(timer.key(code, true, false, 120_300));
            assertFalse(timer.key(code, false, false, 121_000));
        }
    }

    @Test public void aMissingReleaseDoesNotTrapOtherKeysOrANewPress() {
        timer.resume(120, 0);
        assertTrue(timer.due(120_000));
        assertTrue(timer.key(OK, false, false, 121_000));
        assertFalse(timer.key(BACK, false, false, 122_000));
        assertFalse(timer.key(OK, false, false, 123_000));
    }

    @Test public void pauseAndStopCancelAndBackgroundConfigurationCannotRearm() {
        timer.resume(120, 0);
        timer.pause();
        timer.pause(); // onStop after onPause must be harmless.
        timer.configure(300, 1_000);
        timer.reset(5_000);
        assertEquals(0, timer.deadline());
        assertFalse(timer.due(Long.MAX_VALUE));
        timer.resume(300, 400_000);
        assertFalse(timer.due(699_999));
        assertTrue(timer.due(700_000));
        timer.pause();
        assertFalse(timer.showing());
        assertEquals(0, timer.deadline());
    }

    @Test public void switchingOffDismissesAndCancelsTheSaver() {
        timer.resume(120, 0);
        assertTrue(timer.due(120_000));
        timer.configure(0, 130_000);
        assertFalse(timer.showing());
        assertEquals(0, timer.deadline());
        assertFalse(timer.due(Long.MAX_VALUE));
    }
}
