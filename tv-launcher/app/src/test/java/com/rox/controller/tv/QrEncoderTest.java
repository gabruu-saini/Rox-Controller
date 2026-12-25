package com.rox.controller.tv;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class QrEncoderTest {

    @Test
    public void testMatrixSizeFinderPatternsAndDeterminism() {
        String shortPayload = "rox://pair?h=10.0.2.2&p=8080&otp=ABCDEFGHIJKLMNOPQRSTUV"; // 55 bytes -> V4 (33x33)
        boolean[][] m1 = QrEncoder.encode(shortPayload);
        boolean[][] m2 = QrEncoder.encode(shortPayload);
        assertEquals(33, m1.length);
        assertEquals(33, m1[0].length);
        // Deterministic output
        for (int r = 0; r < m1.length; r++) {
            for (int c = 0; c < m1[r].length; c++) {
                assertEquals(m1[r][c], m2[r][c]);
            }
        }
        assertFinderPattern(m1, 0, 0);
        assertFinderPattern(m1, 0, m1.length - 7);
        assertFinderPattern(m1, m1.length - 7, 0);
        // Dark module always at (size - 8, 8)
        assertTrue(m1[m1.length - 8][8]);

        // Longer payload (<= 106 bytes) selects V6 (41x41)
        String longPayload = "rox://pair?h=192.168.100.200&p=8080&otp=" + "A".repeat(60);
        assertTrue(longPayload.length() <= 106);
        boolean[][] mLong = QrEncoder.encode(longPayload);
        assertEquals(41, mLong.length);
        assertFinderPattern(mLong, 0, 0);
        assertFinderPattern(mLong, 0, mLong.length - 7);
        assertFinderPattern(mLong, mLong.length - 7, 0);

        // Short payload (<= 26 bytes) selects V2 (25x25)
        boolean[][] mSmall = QrEncoder.encode("hello world");
        assertEquals(25, mSmall.length);
        assertFinderPattern(mSmall, 0, 0);
    }

    @Test(expected = IllegalArgumentException.class)
    public void testRejectsOversizedPayload() {
        QrEncoder.encode("x".repeat(107));
    }

    private static void assertFinderPattern(boolean[][] m, int top, int left) {
        for (int r = 0; r < 7; r++) {
            for (int c = 0; c < 7; c++) {
                boolean expectedDark = r == 0 || r == 6 || c == 0 || c == 6
                        || (r >= 2 && r <= 4 && c >= 2 && c <= 4);
                if (expectedDark) {
                    assertTrue("Expected dark at (" + (top + r) + "," + (left + c) + ")", m[top + r][left + c]);
                } else {
                    assertFalse("Expected light at (" + (top + r) + "," + (left + c) + ")", m[top + r][left + c]);
                }
            }
        }
    }
}
