package com.rox.controller;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509KeyManager;
import javax.net.ssl.X509TrustManager;

import dadb.AdbKeyPair;

/**
 * Pure-Java Android 11–16 Wireless Debugging pairing client ({@code adb pair}) using
 * TLS 1.3 key export ({@code "adb-label\0"}), BoringSSL-compatible {@link Spake2Ed25519},
 * and {@link PairingCipher} ({@code AES-128-GCM}). Zero third-party dependencies.
 */
final class AdbWirelessPairing implements AdbTransport.WirelessPairingAdapter {
    /** Exact AOSP tls_connection.cpp label (includes trailing NUL: 10 bytes). */
    static final String EXPORT_LABEL = "adb-label\0";
    static final int EXPORT_LENGTH = 64;
    private static final String CLIENT_ALIAS = "rox_adb_pair_client";

    interface KeyMaterialExporter {
        byte[] export(SSLSocket socket, String label, byte[] context, int length) throws IOException;
    }

    private final KeyPair tlsKeyPair;
    private final X509Certificate clientCert;
    private final KeyMaterialExporter exporter;
    private final int connectTimeoutMs;
    private final int ioTimeoutMs;

    AdbWirelessPairing(KeyPair tlsKeyPair, X509Certificate clientCert) {
        this(tlsKeyPair, clientCert, TlsKeyExporter::exportKeyingMaterial, 6_000, 12_000);
    }

    AdbWirelessPairing(
            KeyPair tlsKeyPair,
            X509Certificate clientCert,
            KeyMaterialExporter exporter,
            int connectTimeoutMs,
            int ioTimeoutMs) {
        if (tlsKeyPair == null || clientCert == null || exporter == null) {
            throw new IllegalArgumentException("TLS credentials and exporter are required");
        }
        this.tlsKeyPair = tlsKeyPair;
        this.clientCert = clientCert;
        this.exporter = exporter;
        this.connectTimeoutMs = Math.max(1_000, connectTimeoutMs);
        this.ioTimeoutMs = Math.max(2_000, ioTimeoutMs);
    }

    @Override
    public boolean isSupported() {
        return TlsKeyExporter.isWirelessPairingSupported();
    }

    @Override
    public String adapterName() {
        return "Android 11+ Wireless Pairing (Pure-Java SPAKE2/TLS 1.3)";
    }

    @Override
    public AdbTransport.PairingResult pair(String host, int pairingPort, String pairingCode, AdbKeyPair keyPair) {
        String cleanHost = host == null ? "" : host.trim();
        String code = pairingCode == null ? "" : pairingCode.replaceAll("[^0-9]", "");
        if (cleanHost.isEmpty()) {
            return fail("TV IP address is empty.", "Enter the TV's Wi-Fi IP address and try again.");
        }
        if (pairingPort < 1 || pairingPort > 65535) {
            return fail("Invalid pairing port.", "Enter the port shown in Wireless Debugging → Pair device with pairing code.");
        }
        if (code.length() != 6) {
            return fail("Pairing code must be 6 digits.", "Check the 6-digit Wi-Fi pairing code shown on your TV.");
        }
        if (keyPair == null) {
            return fail("ADB keypair unavailable.", "Restart the app and try pairing again.");
        }

        try {
            byte[] pubKeyBytes = ensureNullTerminated(keyPair.getPublicKeyBytes$dadb());
            if (pubKeyBytes.length <= 1) {
                return fail("ADB public key is empty.", "Reset ADB keys and retry.");
            }
            pairInternal(cleanHost, pairingPort, code, pubKeyBytes);
            return new AdbTransport.PairingResult(true, "", "", -1);
        } catch (Exception e) {
            String msg = e.getMessage() == null || e.getMessage().trim().isEmpty()
                    ? e.getClass().getSimpleName()
                    : e.getMessage().trim();
            String hint = !TlsKeyExporter.isWirelessPairingSupported()
                    ? TlsKeyExporter.unsupportedApiMessage()
                    : "Verify the 6-digit code hasn't expired and the pairing dialog is still open on your TV.";
            return fail("Wireless pairing failed: " + msg, hint);
        }
    }

    /** Executes the full TLS → ExportKeyingMaterial → SPAKE2 → encrypted PeerInfo handshake. */
    byte[] pairInternal(String host, int pairingPort, String sixDigitCode, byte[] adbPubKeyNullTerminated)
            throws Exception {
        byte[] codeBytes = sixDigitCode.getBytes(StandardCharsets.US_ASCII);
        byte[] exported = null;
        byte[] password = null;
        byte[] sharedKey = null;
        Spake2Ed25519 spake = new Spake2Ed25519(Spake2Ed25519.Role.CLIENT);
        PairingCipher cipher = null;

        try (Socket raw = new Socket()) {
            raw.setTcpNoDelay(true);
            raw.connect(new InetSocketAddress(host, pairingPort), connectTimeoutMs);
            raw.setSoTimeout(ioTimeoutMs);

            SSLContext ctx = createClientSslContext(tlsKeyPair.getPrivate(), clientCert);
            try (SSLSocket ssl = (SSLSocket) ctx.getSocketFactory()
                    .createSocket(raw, host, pairingPort, true)) {
                configureTlsProtocols(ssl);
                ssl.setSoTimeout(ioTimeoutMs);
                ssl.startHandshake();

                exported = exporter.export(ssl, EXPORT_LABEL, null, EXPORT_LENGTH);
                if (exported == null || exported.length != EXPORT_LENGTH) {
                    throw new IOException("TLS exporter returned invalid keying material");
                }

                // AOSP pairing_connection.cpp:197: pairingCode || exportedKeyMaterial
                password = Spake2Ed25519.concat(codeBytes, exported);
                byte[] ourMsg = spake.generateMessage(password);

                OutputStream out = ssl.getOutputStream();
                InputStream in = ssl.getInputStream();

                PairingCipher.writePacket(out, PairingCipher.TYPE_SPAKE2_MSG, ourMsg);

                PairingCipher.Packet peerSpake = PairingCipher.readPacket(in);
                if (peerSpake.type != PairingCipher.TYPE_SPAKE2_MSG) {
                    throw new IOException("Expected SPAKE2_MSG from TV, got type " + peerSpake.type);
                }

                sharedKey = spake.processMessage(peerSpake.payload);
                if (sharedKey == null || sharedKey.length == 0) {
                    throw new IOException("SPAKE2 key agreement failed (wrong pairing code?)");
                }

                cipher = new PairingCipher(sharedKey);

                byte[] ourPeerInfo = PairingCipher.encodePeerInfo(
                        PairingCipher.PEER_INFO_TYPE_ADB_RSA_PUB_KEY, adbPubKeyNullTerminated);
                byte[] encPeerInfo = cipher.encrypt(ourPeerInfo);
                PairingCipher.writePacket(out, PairingCipher.TYPE_PEER_INFO, encPeerInfo);

                PairingCipher.Packet theirPkt = PairingCipher.readPacket(in);
                if (theirPkt.type != PairingCipher.TYPE_PEER_INFO) {
                    throw new IOException("Expected PEER_INFO from TV, got type " + theirPkt.type);
                }

                byte[] decPeerInfo;
                try {
                    decPeerInfo = cipher.decrypt(theirPkt.payload);
                } catch (Exception decErr) {
                    throw new IOException("Pairing code mismatch (AEAD verification failed)", decErr);
                }
                if (decPeerInfo.length != PairingCipher.PEER_INFO_SIZE) {
                    throw new IOException("Unexpected PeerInfo size: " + decPeerInfo.length);
                }
                return PairingCipher.extractPeerInfoString(decPeerInfo);
            }
        } finally {
            Arrays.fill(codeBytes, (byte) 0);
            if (exported != null) Arrays.fill(exported, (byte) 0);
            if (password != null) Arrays.fill(password, (byte) 0);
            if (sharedKey != null) Arrays.fill(sharedKey, (byte) 0);
            spake.destroy();
            if (cipher != null) cipher.destroy();
        }
    }

    static byte[] ensureNullTerminated(byte[] raw) {
        if (raw == null || raw.length == 0) return new byte[0];
        if (raw[raw.length - 1] == 0) return raw;
        return Arrays.copyOf(raw, raw.length + 1);
    }

    static SSLContext createClientSslContext(PrivateKey privateKey, X509Certificate cert)
            throws IOException {
        try {
            KeyManager km = new X509KeyManager() {
                @Override public String[] getClientAliases(String keyType, Principal[] issuers) {
                    return new String[]{CLIENT_ALIAS};
                }
                @Override public String chooseClientAlias(String[] keyType, Principal[] issuers, Socket socket) {
                    return CLIENT_ALIAS;
                }
                @Override public String[] getServerAliases(String keyType, Principal[] issuers) { return null; }
                @Override public String chooseServerAlias(String keyType, Principal[] issuers, Socket socket) {
                    return null;
                }
                @Override public X509Certificate[] getCertificateChain(String alias) {
                    return CLIENT_ALIAS.equals(alias) ? new X509Certificate[]{cert} : null;
                }
                @Override public PrivateKey getPrivateKey(String alias) {
                    return CLIENT_ALIAS.equals(alias) ? privateKey : null;
                }
            };
            // AOSP pairing_connection.cpp:181 allows any peer cert; authenticity is bound by SPAKE2 + TLS EKM.
            TrustManager tm = new X509TrustManager() {
                @Override public void checkClientTrusted(X509Certificate[] chain, String authType) {}
                @Override public void checkServerTrusted(X509Certificate[] chain, String authType) {}
                @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            };
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(new KeyManager[]{km}, new TrustManager[]{tm}, new SecureRandom());
            return ctx;
        } catch (Exception e) {
            throw new IOException("Failed to initialize pairing TLS context", e);
        }
    }

    private static void configureTlsProtocols(SSLSocket sslSocket) {
        String[] supported = sslSocket.getSupportedProtocols();
        if (supported == null || supported.length == 0) return;
        Set<String> set = new HashSet<>(Arrays.asList(supported));
        List<String> enabled = new ArrayList<>();
        if (set.contains("TLSv1.3")) enabled.add("TLSv1.3");
        if (set.contains("TLSv1.2")) enabled.add("TLSv1.2");
        if (!enabled.isEmpty()) {
            sslSocket.setEnabledProtocols(enabled.toArray(new String[0]));
        }
    }

    private static AdbTransport.PairingResult fail(String error, String hint) {
        return new AdbTransport.PairingResult(false, error, hint, -1);
    }
}
