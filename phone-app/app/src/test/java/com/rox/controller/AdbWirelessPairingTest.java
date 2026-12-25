package com.rox.controller;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class AdbWirelessPairingTest {

    @Test
    public void hkdfSha256MatchesRfc5869Vector1() {
        byte[] ikm = new byte[22];
        Arrays.fill(ikm, (byte) 0x0b);
        byte[] salt = Spake2Ed25519.hexToBytes("000102030405060708090a0b0c");
        byte[] info = Spake2Ed25519.hexToBytes("f0f1f2f3f4f5f6f7f8f9");
        byte[] expected = Spake2Ed25519.hexToBytes(
                "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865");
        assertArrayEquals(expected, PairingCipher.hkdfSha256(ikm, salt, info, 42));
    }

    @Test
    public void pairingCipherNonceRoundTripAndTamperRejection() throws Exception {
        byte[] nonce = PairingCipher.buildNonce(0x0102030405060708L);
        assertArrayEquals(
                new byte[]{0x08, 0x07, 0x06, 0x05, 0x04, 0x03, 0x02, 0x01, 0, 0, 0, 0},
                nonce);

        byte[] shared = new byte[64];
        Arrays.fill(shared, (byte) 0x42);
        PairingCipher enc = new PairingCipher(shared);
        PairingCipher dec = new PairingCipher(shared);

        byte[] peerInfo = PairingCipher.encodePeerInfo(
                PairingCipher.PEER_INFO_TYPE_ADB_RSA_PUB_KEY,
                "QAAA_TEST_KEY user@rox\0".getBytes(StandardCharsets.US_ASCII));
        assertEquals(PairingCipher.PEER_INFO_SIZE, peerInfo.length);

        byte[] ct = enc.encrypt(peerInfo);
        assertEquals(PairingCipher.PEER_INFO_SIZE + 16, ct.length);
        byte[] pt = dec.decrypt(ct);
        assertArrayEquals(peerInfo, pt);
        assertEquals("QAAA_TEST_KEY user@rox",
                new String(PairingCipher.extractPeerInfoString(pt), StandardCharsets.US_ASCII));

        // Second packet advances nonce sequence cleanly; tampered tag fails
        byte[] ct2 = enc.encrypt(peerInfo);
        ct2[ct2.length - 1] ^= 0x01;
        try {
            dec.decrypt(ct2);
            fail("Expected AEAD tag failure on tampered ciphertext");
        } catch (Exception expected) {
            // ok
        }
    }

    @Test
    public void packetHeaderSerializesBigEndianAndRejectsInvalidFrames() throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] payload = new byte[]{1, 2, 3, 4};
        PairingCipher.writePacket(bo, PairingCipher.TYPE_SPAKE2_MSG, payload);
        byte[] wire = bo.toByteArray();
        assertArrayEquals(new byte[]{1, 0, 0, 0, 0, 4, 1, 2, 3, 4}, wire);

        PairingCipher.Packet pkt = PairingCipher.readPacket(new ByteArrayInputStream(wire));
        assertEquals(PairingCipher.PACKET_VERSION, pkt.version);
        assertEquals(PairingCipher.TYPE_SPAKE2_MSG, pkt.type);
        assertArrayEquals(payload, pkt.payload);

        try {
            PairingCipher.readPacket(new ByteArrayInputStream(new byte[]{2, 0, 0, 0, 0, 4, 1, 2, 3, 4}));
            fail("Expected rejection on bad header version");
        } catch (Exception expected) {
            // ok
        }
    }

    @Test
    public void endToEndMockWirelessPairingServerExchangesPeerInfo() throws Exception {
        runMockPairingTest("654321", "654321", true);
        runMockPairingTest("654321", "111111", false);
    }

    private static void runMockPairingTest(String clientCode, String serverCode, boolean expectOk)
            throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        KeyPair clientKp = kpg.generateKeyPair();
        X509Certificate clientCert = AdbX509CertBuilder.buildSelfSigned(clientKp, "RoxClient", "Rox", 2);
        KeyPair serverKp = kpg.generateKeyPair();
        X509Certificate serverCert = AdbX509CertBuilder.buildSelfSigned(serverKp, "MockTvPair", "Rox", 2);

        byte[] mockEkm = new byte[64];
        Arrays.fill(mockEkm, (byte) 0x7E);
        byte[] expectedPubKey = "QAAA_RUNTIME_MOCK_PUBKEY rox@phone\0".getBytes(StandardCharsets.US_ASCII);
        byte[] serverGuid = "adb-MOCK-GUID-1234\0".getBytes(StandardCharsets.US_ASCII);

        SSLContext serverCtx = buildServerSslContext(serverKp, serverCert);
        AtomicReference<byte[]> receivedByServer = new AtomicReference<>();
        AtomicReference<String> seenLabel = new AtomicReference<>();

        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            int port = listener.getLocalPort();
            Thread server = new Thread(() -> {
                try (Socket raw = listener.accept()) {
                    SSLSocketFactory sf = serverCtx.getSocketFactory();
                    try (SSLSocket ssl = (SSLSocket) sf.createSocket(
                            raw, raw.getInetAddress().getHostAddress(), raw.getPort(), true)) {
                        ssl.setUseClientMode(false);
                        ssl.setNeedClientAuth(true);
                        ssl.startHandshake();

                        InputStream in = ssl.getInputStream();
                        OutputStream out = ssl.getOutputStream();

                        PairingCipher.Packet clientSpake = PairingCipher.readPacket(in);
                        Spake2Ed25519 sSpake = new Spake2Ed25519(Spake2Ed25519.Role.SERVER);
                        byte[] sPw = Spake2Ed25519.concat(serverCode.getBytes(StandardCharsets.US_ASCII), mockEkm);
                        byte[] sMsg = sSpake.generateMessage(sPw);
                        PairingCipher.writePacket(out, PairingCipher.TYPE_SPAKE2_MSG, sMsg);

                        byte[] shared = sSpake.processMessage(clientSpake.payload);
                        PairingCipher sCipher = new PairingCipher(shared);

                        PairingCipher.Packet clientPeer = PairingCipher.readPacket(in);
                        byte[] dec = sCipher.decrypt(clientPeer.payload);
                        receivedByServer.set(PairingCipher.extractPeerInfoString(dec));

                        byte[] sPeer = PairingCipher.encodePeerInfo(
                                PairingCipher.PEER_INFO_TYPE_ADB_DEVICE_GUID, serverGuid);
                        PairingCipher.writePacket(out, PairingCipher.TYPE_PEER_INFO, sCipher.encrypt(sPeer));
                    }
                } catch (Throwable ignored) {
                }
            }, "mock-adb-pair");
            server.setDaemon(true);
            server.start();

            AdbWirelessPairing client = new AdbWirelessPairing(
                    clientKp, clientCert, (sock, label, ctx, len) -> {
                seenLabel.set(label);
                return mockEkm.clone();
            }, 3000, 5000);

            if (expectOk) {
                byte[] guidOut = client.pairInternal("127.0.0.1", port, clientCode, expectedPubKey);
                assertEquals("adb-label\0", seenLabel.get());
                assertEquals("adb-MOCK-GUID-1234", new String(guidOut, StandardCharsets.US_ASCII));
                assertEquals("QAAA_RUNTIME_MOCK_PUBKEY rox@phone",
                        new String(receivedByServer.get(), StandardCharsets.US_ASCII));
            } else {
                try {
                    client.pairInternal("127.0.0.1", port, clientCode, expectedPubKey);
                    fail("Expected pairing failure with wrong 6-digit code");
                } catch (Exception expected) {
                    assertFalse(expected.getMessage() == null || expected.getMessage().isEmpty());
                }
            }
            server.join(4000);
        }
    }

    private static SSLContext buildServerSslContext(KeyPair serverKp, X509Certificate serverCert)
            throws Exception {
        char[] pass = new char[0];
        KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
        ks.load(null, pass);
        ks.setKeyEntry("server", serverKp.getPrivate(), pass, new Certificate[]{serverCert});
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, pass);
        TrustManager tm = new X509TrustManager() {
            @Override public void checkClientTrusted(X509Certificate[] chain, String authType) {}
            @Override public void checkServerTrusted(X509Certificate[] chain, String authType) {}
            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        };
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), new TrustManager[]{tm}, null);
        return ctx;
    }
}
