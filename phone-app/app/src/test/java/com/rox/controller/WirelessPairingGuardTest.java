package com.rox.controller;

import org.junit.Test;

import java.io.IOException;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class WirelessPairingGuardTest {

    @Test
    public void api31GuardrailMatchesAndroidSRequirement() {
        assertFalse(TlsKeyExporter.isWirelessPairingSupported(26));
        assertFalse(TlsKeyExporter.isWirelessPairingSupported(30));
        assertTrue(TlsKeyExporter.isWirelessPairingSupported(31));
        assertTrue(TlsKeyExporter.isWirelessPairingSupported(36));
    }

    @Test
    public void fallbackGuidanceMentionsApi31Port5555AndQr() {
        String msg = TlsKeyExporter.unsupportedApiMessage();
        assertFalse(msg.trim().isEmpty());
        assertTrue(msg.contains("31"));
        assertTrue(msg.contains("5555"));
        assertTrue(msg.contains("QR"));
    }

    @Test
    public void exportKeyingMaterialThrowsCleanIoExceptionOnPreApi31() {
        try {
            TlsKeyExporter.exportKeyingMaterial(null, "EXPORTER-adb-pairing", new byte[0], 64);
            fail("Expected IOException when SDK_INT < 31");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("5555"));
        }
    }
}
