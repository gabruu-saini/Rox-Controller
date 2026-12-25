package com.rox.controller;

import org.junit.Test;

import java.net.InetAddress;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.cert.X509Certificate;
import java.util.Arrays;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class AdbMdnsDiscoveryTest {

    @Test
    public void normalizesAndFiltersAdbTlsServiceTypes() {
        assertEquals("_adb-tls-pairing._tcp.", AdbMdnsDiscovery.normalizeServiceType("_adb-tls-pairing._tcp"));
        assertEquals("_adb-tls-connect._tcp.", AdbMdnsDiscovery.normalizeServiceType(" _ADB-TLS-CONNECT._TCP. "));
        assertTrue(AdbMdnsDiscovery.isSupportedServiceType("_adb-tls-pairing._tcp"));
        assertTrue(AdbMdnsDiscovery.isSupportedServiceType("_adb-tls-connect._tcp."));
        assertFalse(AdbMdnsDiscovery.isSupportedServiceType("_http._tcp."));
    }

    @Test
    public void prefersSiteLocalIpv4OverIpv6AndLoopback() throws Exception {
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        InetAddress ipv6 = InetAddress.getByName("fe80::1");
        InetAddress lanV4 = InetAddress.getByName("192.168.1.42");
        assertEquals("192.168.1.42", AdbMdnsDiscovery.selectPreferredHost(Arrays.asList(loopback, ipv6, lanV4)));

        InetAddress pubV4 = InetAddress.getByName("8.8.8.8");
        assertEquals("8.8.8.8", AdbMdnsDiscovery.selectPreferredHost(Arrays.asList(loopback, ipv6, pubV4)));
    }

    @Test
    public void strictHostPortParserValidatesManualInputs() {
        AdbTransport.Endpoint ep = AdbMdnsDiscovery.parseHostAndPortStrict("192.168.1.50:37123");
        assertNotNull(ep);
        assertEquals("192.168.1.50", ep.host);
        assertEquals(37123, ep.port);

        AdbTransport.Endpoint v6 = AdbMdnsDiscovery.parseHostAndPortStrict("[::1]:40123");
        assertNotNull(v6);
        assertEquals("::1", v6.host);
        assertEquals(40123, v6.port);

        assertNull(AdbMdnsDiscovery.parseHostAndPortStrict("192.168.1.50"));
        assertNull(AdbMdnsDiscovery.parseHostAndPortStrict("192.168.1.50:99999"));
        assertNull(AdbMdnsDiscovery.parseHostAndPortStrict("bad host:37123"));
        assertNull(AdbMdnsDiscovery.parseHostAndPortStrict(""));
    }

    @Test
    public void wirelessPairingValidatesInputsAndReportsApi31Message() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        KeyPair kp = kpg.generateKeyPair();
        X509Certificate cert = AdbX509CertBuilder.buildSelfSigned(kp);
        AdbWirelessPairing p = new AdbWirelessPairing(kp, cert);

        assertFalse(p.pair("", 37123, "123456", null).ok);
        assertFalse(p.pair("192.168.1.50", 0, "123456", null).ok);
        assertFalse(p.pair("192.168.1.50", 37123, "123", null).ok);
        assertFalse(TlsKeyExporter.isWirelessPairingSupported(30));
        assertTrue(TlsKeyExporter.isWirelessPairingSupported(31));
    }
}
