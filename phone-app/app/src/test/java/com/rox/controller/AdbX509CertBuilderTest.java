package com.rox.controller;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Arrays;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class AdbX509CertBuilderTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void buildsValidSelfSignedX509v3CertFromRuntimeRsaKey() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        KeyPair kp = kpg.generateKeyPair();

        X509Certificate built = AdbX509CertBuilder.buildSelfSigned(kp);
        byte[] der = built.getEncoded();
        X509Certificate parsed = (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(der));

        assertEquals(3, parsed.getVersion());
        parsed.checkValidity();
        parsed.verify(kp.getPublic());
        assertArrayEquals(kp.getPublic().getEncoded(), parsed.getPublicKey().getEncoded());
        assertEquals("SHA256withRSA", parsed.getSigAlgName());
        assertEquals(-1, parsed.getBasicConstraints()); // CA:FALSE
        boolean[] ku = parsed.getKeyUsage();
        assertNotNull(ku);
        assertTrue("digitalSignature bit must be set", ku[0]);
        assertTrue("keyEncipherment bit must be set", ku[2]);
        assertTrue(parsed.getSubjectX500Principal().getName().contains("CN=RoxController"));
        assertEquals(parsed.getSubjectX500Principal(), parsed.getIssuerX500Principal());
    }

    @Test
    public void adbKeyStoreDerivesKeyPairAndCachesMatchingCert() throws Exception {
        File dir = tmp.newFolder("adb_keys");
        KeyPair kp = AdbKeyStore.loadOrCreateKeyPair(dir);
        assertNotNull(kp);
        assertNotNull(kp.getPrivate());
        assertNotNull(kp.getPublic());

        X509Certificate c1 = AdbKeyStore.loadOrCreateCertificate(dir);
        c1.checkValidity();
        c1.verify(kp.getPublic());
        assertArrayEquals(kp.getPublic().getEncoded(), c1.getPublicKey().getEncoded());

        // Second call reuses persisted certificate matching the same keypair.
        X509Certificate c2 = AdbKeyStore.loadOrCreateCertificate(dir);
        assertTrue(Arrays.equals(c1.getEncoded(), c2.getEncoded()));
    }
}
