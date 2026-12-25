package com.rox.controller;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class QrPairParserTest {

    @Test
    public void testValidPayloadParsing() {
        QrPairParser.ParsedPair p = QrPairParser.parse("rox://pair?h=192.168.1.6&p=8080&otp=AbCdEfGhIjKlMnOpQrStUv");
        assertNotNull(p);
        assertEquals("192.168.1.6", p.host);
        assertEquals(8080, p.port);
        assertEquals("AbCdEfGhIjKlMnOpQrStUv", p.otp);

        // Default port when omitted
        QrPairParser.ParsedPair def = QrPairParser.parse("rox://pair?h=10.0.2.2&otp=1234567890ab");
        assertNotNull(def);
        assertEquals("10.0.2.2", def.host);
        assertEquals(8080, def.port);
    }

    @Test
    public void testRejectsInvalidSchemeHostPortAndOtp() {
        assertNull(QrPairParser.parse(null));
        assertNull(QrPairParser.parse(""));
        assertNull(QrPairParser.parse("http://pair?h=192.168.1.6&p=8080&otp=AbCdEfGhIjKlMnOp"));
        assertNull(QrPairParser.parse("rox://other?h=192.168.1.6&p=8080&otp=AbCdEfGhIjKlMnOp"));
        assertNull(QrPairParser.parse("rox://pair?h=999.168.1.6&p=8080&otp=AbCdEfGhIjKlMnOp"));
        assertNull(QrPairParser.parse("rox://pair?h=192.168.1&p=8080&otp=AbCdEfGhIjKlMnOp"));
        assertNull(QrPairParser.parse("rox://pair?h=192.168.1.6&p=0&otp=AbCdEfGhIjKlMnOp"));
        assertNull(QrPairParser.parse("rox://pair?h=192.168.1.6&p=70000&otp=AbCdEfGhIjKlMnOp"));
        assertNull(QrPairParser.parse("rox://pair?h=192.168.1.6&p=abc&otp=AbCdEfGhIjKlMnOp"));
        assertNull(QrPairParser.parse("rox://pair?h=192.168.1.6&p=8080&otp=short"));
        assertNull(QrPairParser.parse("rox://pair?h=192.168.1.6&p=8080&otp=bad!otp@chars#123"));
        assertNull(QrPairParser.parse("rox://pair?h=192.168.1.6&p=8080"));
    }

    @Test
    public void testFallbackDecisionForOlderTvs() {
        assertTrue(QrPairParser.shouldFallbackToPrompt(404));
        assertFalse(QrPairParser.shouldFallbackToPrompt(200));
        assertFalse(QrPairParser.shouldFallbackToPrompt(403));
        assertFalse(QrPairParser.shouldFallbackToPrompt(429));
        assertFalse(QrPairParser.shouldFallbackToPrompt(0));
    }
}
