package com.rox.controller;

import org.junit.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import dadb.AdbKeyPair;
import dadb.AdbMessage;
import dadb.AdbReader;
import dadb.AdbWriter;
import dadb.Constants;
import okio.Okio;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class TlsDadbTest {

    @Test
    public void exactSliceGuardsDadbPayloadChecksumQuirk() {
        byte[] backing = new byte[]{9, 9, 1, 2, 3, 8, 8};
        byte[] sliced = TlsDadb.exactSlice(backing, 2, 3);
        assertArrayEquals(new byte[]{1, 2, 3}, sliced);
        assertEquals(3, sliced.length);

        assertNull(TlsDadb.exactSlice(null, 0, 0));
        assertNull(TlsDadb.exactSlice(backing, 0, 0));

        byte[] full = new byte[]{4, 5, 6};
        assertEquals(3, TlsDadb.exactSlice(full, 0, 3).length);
    }

    @Test
    public void parseFeaturesHandlesBannerAndNullTerminator() {
        Set<String> f = TlsDadb.parseFeatures(
                "device::ro.product.model=MockTV;features=shell_v2,cmd,stat_v2\0");
        assertTrue(f.contains("shell_v2"));
        assertTrue(f.contains("cmd"));
        assertTrue(f.contains("stat_v2"));
        assertFalse(f.contains("unknown"));
    }

    @Test
    public void endToEndMockStlsMtlsHandshakeSucceeds() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        KeyPair clientKp = kpg.generateKeyPair();
        X509Certificate clientCert = AdbX509CertBuilder.buildSelfSigned(clientKp, "RoxClient", "Rox", 2);
        KeyPair serverKp = kpg.generateKeyPair();
        X509Certificate serverCert = AdbX509CertBuilder.buildSelfSigned(serverKp, "MockAdbd", "Rox", 2);
        AdbKeyPair adbKp = new AdbKeyPair(clientKp.getPrivate(), new byte[]{0});

        SSLContext serverCtx = buildServerSslContext(serverKp, serverCert);
        AtomicReference<X509Certificate> seenClientCert = new AtomicReference<>();
        AtomicReference<Throwable> serverErr = new AtomicReference<>();
        AtomicReference<Integer> seenCnxnVersion = new AtomicReference<>();
        AtomicReference<Integer> seenStlsAckVersion = new AtomicReference<>();
        AtomicReference<Integer> seenStlsAckLen = new AtomicReference<>();
        CountDownLatch clientDone = new CountDownLatch(1);

        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            int port = listener.getLocalPort();
            Thread serverThread = new Thread(() -> {
                try (Socket raw = listener.accept()) {
                    raw.setSoTimeout(5000);
                    AdbReader r = new AdbReader(Okio.source(raw));
                    AdbWriter w = new AdbWriter(Okio.sink(raw));

                    AdbMessage cnxn = r.readMessage();
                    if (cnxn.getCommand() != Constants.CMD_CNXN) {
                        throw new IOException("Expected CNXN, got " + cnxn.getCommand());
                    }
                    seenCnxnVersion.set(cnxn.getArg0());

                    // Instruct client to upgrade via STLS
                    w.write(TlsDadb.CMD_STLS, TlsDadb.STLS_VERSION, 0, null, 0, 0);

                    AdbMessage stlsAck = r.readMessage();
                    if (stlsAck.getCommand() != TlsDadb.CMD_STLS) {
                        throw new IOException("Expected STLS ack, got " + stlsAck.getCommand());
                    }
                    seenStlsAckVersion.set(stlsAck.getArg0());
                    seenStlsAckLen.set(stlsAck.getPayloadLength());

                    SSLSocketFactory sf = serverCtx.getSocketFactory();
                    try (SSLSocket tls = (SSLSocket) sf.createSocket(
                            raw, raw.getInetAddress().getHostAddress(), raw.getPort(), true)) {
                        tls.setUseClientMode(false);
                        tls.setNeedClientAuth(true);
                        tls.setEnabledProtocols(new String[]{"TLSv1.3", "TLSv1.2"});
                        tls.startHandshake();

                        Certificate[] peers = tls.getSession().getPeerCertificates();
                        if (peers.length > 0 && peers[0] instanceof X509Certificate) {
                            seenClientCert.set((X509Certificate) peers[0]);
                        }

                        AdbWriter tlsWriter = new AdbWriter(Okio.sink(tls));
                        byte[] banner = "device::ro.product.model=MockTV;features=shell_v2,cmd\0"
                                .getBytes(StandardCharsets.UTF_8);
                        tlsWriter.write(Constants.CMD_CNXN, TlsDadb.CNXN_VERSION_TLS,
                                Constants.CONNECT_MAXDATA, banner, 0, banner.length);
                        clientDone.await(5, TimeUnit.SECONDS);
                    }
                } catch (Throwable t) {
                    serverErr.set(t);
                }
            }, "mock-stls-server");
            serverThread.setDaemon(true);
            serverThread.start();

            try (TlsDadb client = TlsDadb.connect(
                    "127.0.0.1", port, adbKp, clientKp, clientCert, 3000, 5000)) {
                assertTrue("Expected TLS active after STLS", client.isTlsActive());
                assertTrue("Expected TLSv1.2/1.3, got " + client.getNegotiatedProtocol(),
                        client.getNegotiatedProtocol().startsWith("TLSv1."));
                assertTrue(client.supportsFeature("shell_v2"));
                assertTrue(client.supportsFeature("cmd"));
            } finally {
                clientDone.countDown();
            }

            serverThread.join(5000);
            if (serverErr.get() != null) {
                throw new AssertionError("Mock STLS server failed: " + serverErr.get(), serverErr.get());
            }
            assertEquals(Integer.valueOf(TlsDadb.CNXN_VERSION_TLS), seenCnxnVersion.get());
            assertEquals(Integer.valueOf(TlsDadb.STLS_VERSION), seenStlsAckVersion.get());
            assertEquals(Integer.valueOf(0), seenStlsAckLen.get());
            assertNotNull("Server must receive client X.509 cert during mTLS", seenClientCert.get());
            assertArrayEquals(
                    clientKp.getPublic().getEncoded(),
                    seenClientCert.get().getPublicKey().getEncoded());
        }
    }

    @Test
    public void handlesPlaintextCnxnFallbackCleanly() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        KeyPair clientKp = kpg.generateKeyPair();
        X509Certificate clientCert = AdbX509CertBuilder.buildSelfSigned(clientKp, "RoxClient", "Rox", 2);
        AdbKeyPair adbKp = new AdbKeyPair(clientKp.getPrivate(), new byte[]{0});

        CountDownLatch plainDone = new CountDownLatch(1);
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            int port = listener.getLocalPort();
            Thread server = new Thread(() -> {
                try (Socket s = listener.accept()) {
                    AdbReader r = new AdbReader(Okio.source(s));
                    AdbWriter w = new AdbWriter(Okio.sink(s));
                    r.readMessage();
                    byte[] banner = "device::features=shell_v2\0".getBytes(StandardCharsets.UTF_8);
                    w.write(Constants.CMD_CNXN, Constants.CONNECT_VERSION,
                            Constants.CONNECT_MAXDATA, banner, 0, banner.length);
                    plainDone.await(3, TimeUnit.SECONDS);
                } catch (Throwable ignored) {
                }
            }, "mock-plain-adb");
            server.setDaemon(true);
            server.start();

            try (TlsDadb client = TlsDadb.connect(
                    "127.0.0.1", port, adbKp, clientKp, clientCert, 3000, 3000)) {
                assertFalse(client.isTlsActive());
                assertEquals("plaintext", client.getNegotiatedProtocol());
                assertTrue(client.supportsFeature("shell_v2"));
            } finally {
                plainDone.countDown();
            }
            server.join(3000);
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

        TrustManager acceptSelfSignedClient = new X509TrustManager() {
            @Override public void checkClientTrusted(X509Certificate[] chain, String authType) {}
            @Override public void checkServerTrusted(X509Certificate[] chain, String authType) {}
            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        };

        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), new TrustManager[]{acceptSelfSignedClient}, null);
        return ctx;
    }
}
