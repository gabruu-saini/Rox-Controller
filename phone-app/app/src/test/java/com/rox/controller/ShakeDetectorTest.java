package com.rox.controller;

import org.junit.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.*;

public class ShakeDetectorTest {
    private final ShakeDetector detector = new ShakeDetector();

    @Test public void freshAndUpgradedPreferencesRequireExplicitEnable() {
        Map<String, Boolean> prefs = new HashMap<>();
        assertFalse(ShakeDetector.enabled(prefs::getOrDefault));
        prefs.put("setup_done", true);
        assertFalse(ShakeDetector.enabled(prefs::getOrDefault));
        prefs.put(ShakeDetector.PREFERENCE, true);
        assertTrue(ShakeDetector.enabled(prefs::getOrDefault));
    }

    private boolean peak(long ms) {
        detector.sample(ms - 50, 0, 0, 9.8f);
        return detector.sample(ms, -27, 0, 0);
    }

    @Test public void requiresThreeSeparatedPeaksAndHonorsCooldown() {
        assertFalse(peak(100));
        assertFalse(peak(350));
        assertTrue(peak(550));
        for (int i = 800; i < 10550; i += 200) assertFalse(peak(i));
        assertFalse(peak(10600));
        assertFalse(peak(10800));
        assertTrue(peak(11000));
    }

    @Test public void ignoresHandlingSustainedAccelerationAndIsolatedBumps() {
        for (int i = 0; i < 100; i++) assertFalse(detector.sample(i * 50, 5, 6, 10));
        for (int i = 100; i < 130; i++) assertFalse(detector.sample(i * 50, 27, 0, 0));
        assertFalse(peak(7000));
        assertFalse(peak(9000));
        assertFalse(peak(9250));
        detector.reset();
        assertFalse(peak(9400));
    }
}
