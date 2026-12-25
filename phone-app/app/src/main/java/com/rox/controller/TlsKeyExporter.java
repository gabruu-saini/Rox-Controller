package com.rox.controller;

import android.net.ssl.SSLSockets;
import android.os.Build;

import java.io.IOException;

import javax.net.ssl.SSLSocket;

/**
 * API 31+ guardrail around {@code android.net.ssl.SSLSockets.exportKeyingMaterial(...)},
 * which is required for Android 11+ Wireless Debugging SPAKE2+ pairing (Sub-PR 3b).
 * Isolating the SDK call inside {@link Api31} prevents {@code VerifyError} / {@code NoSuchMethodError}
 * on API 26–30 phones.
 */
public final class TlsKeyExporter {
    public static final int MIN_WIRELESS_PAIRING_API = 31;

    private TlsKeyExporter() {}

    public static boolean isWirelessPairingSupported() {
        return isWirelessPairingSupported(Build.VERSION.SDK_INT);
    }

    /** Pure-Java seam for JVM unit testing. */
    public static boolean isWirelessPairingSupported(int sdkInt) {
        return sdkInt >= MIN_WIRELESS_PAIRING_API;
    }

    public static String unsupportedApiMessage() {
        return "6-digit Wireless Debugging pairing requires a phone running Android 12 or newer (API 31+). "
                + "On this phone, use classic TCP ADB (port 5555) or Scan TV QR to connect.";
    }

    public static byte[] exportKeyingMaterial(
            SSLSocket socket, String label, byte[] context, int length) throws IOException {
        if (!isWirelessPairingSupported()) {
            throw new IOException(unsupportedApiMessage());
        }
        return Api31.export(socket, label, context, length);
    }

    private static final class Api31 {
        static byte[] export(SSLSocket socket, String label, byte[] context, int length) throws IOException {
            byte[] out = SSLSockets.exportKeyingMaterial(socket, label, context, length);
            if (out == null || out.length != length) {
                throw new IOException("TLS exporter returned unexpected keying material length.");
            }
            return out;
        }
    }
}
