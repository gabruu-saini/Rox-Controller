package com.rox.controller;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Pure-Java minimal DER/ASN.1 self-signed X.509 v3 certificate builder for Android 11+ ADB mTLS.
 * Zero third-party dependencies (no BouncyCastle, no Conscrypt).
 */
public final class AdbX509CertBuilder {
    private static final int[] OID_SHA256_WITH_RSA = {1, 2, 840, 113549, 1, 1, 11};
    private static final int[] OID_COMMON_NAME = {2, 5, 4, 3};
    private static final int[] OID_ORGANIZATION = {2, 5, 4, 10};
    private static final int[] OID_BASIC_CONSTRAINTS = {2, 5, 29, 19};
    private static final int[] OID_KEY_USAGE = {2, 5, 29, 15};

    private static final SecureRandom RNG = new SecureRandom();
    private static final TimeZone UTC = TimeZone.getTimeZone("UTC");

    private AdbX509CertBuilder() {}

    public static X509Certificate buildSelfSigned(KeyPair keyPair)
            throws GeneralSecurityException, IOException {
        return buildSelfSigned(keyPair, "RoxController", "Rox", 10);
    }

    public static X509Certificate buildSelfSigned(
            KeyPair keyPair, String commonName, String organization, int validityYears)
            throws GeneralSecurityException, IOException {
        if (keyPair == null || keyPair.getPrivate() == null || keyPair.getPublic() == null) {
            throw new IllegalArgumentException("KeyPair with private and public keys is required.");
        }
        String cn = (commonName == null || commonName.trim().isEmpty()) ? "RoxController" : commonName.trim();
        String org = (organization == null || organization.trim().isEmpty()) ? "Rox" : organization.trim();
        int years = Math.max(1, Math.min(30, validityYears));

        Calendar notBeforeCal = Calendar.getInstance(UTC);
        notBeforeCal.add(Calendar.DAY_OF_MONTH, -1); // tolerate slight TV clock skew
        Date notBefore = notBeforeCal.getTime();

        Calendar notAfterCal = Calendar.getInstance(UTC);
        notAfterCal.add(Calendar.YEAR, years);
        Date notAfter = notAfterCal.getTime();

        byte[] der = buildSelfSignedDer(
                keyPair.getPrivate(), keyPair.getPublic(), cn, org, notBefore, notAfter);
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        return (X509Certificate) cf.generateCertificate(new ByteArrayInputStream(der));
    }

    static byte[] buildSelfSignedDer(
            PrivateKey privateKey,
            PublicKey publicKey,
            String commonName,
            String organization,
            Date notBefore,
            Date notAfter) throws GeneralSecurityException, IOException {
        BigInteger serial = new BigInteger(127, RNG);
        if (serial.signum() <= 0) serial = BigInteger.ONE;

        byte[] sigAlgId = derSeq(derOid(OID_SHA256_WITH_RSA), derNull());
        byte[] name = derSeq(
                derSet(derSeq(derOid(OID_COMMON_NAME), derUtf8String(commonName))),
                derSet(derSeq(derOid(OID_ORGANIZATION), derUtf8String(organization))));
        byte[] validity = derSeq(derTime(notBefore), derTime(notAfter));
        byte[] spki = publicKey.getEncoded();
        if (spki == null || spki.length == 0) {
            throw new GeneralSecurityException("PublicKey does not expose DER SubjectPublicKeyInfo.");
        }

        // BasicConstraints (critical=true, CA:FALSE -> empty SEQUENCE)
        byte[] extBasicConstraints = derSeq(
                derOid(OID_BASIC_CONSTRAINTS),
                derBoolean(true),
                derOctetString(derSeq()));
        // KeyUsage (critical=true, digitalSignature [bit 0] | keyEncipherment [bit 2] = 0xA0)
        byte[] extKeyUsage = derSeq(
                derOid(OID_KEY_USAGE),
                derBoolean(true),
                derOctetString(derBitString(new byte[]{(byte) 0xA0}, 5)));
        byte[] extensions = derExplicit(3, derSeq(extBasicConstraints, extKeyUsage));

        byte[] version = derExplicit(0, derInteger(BigInteger.valueOf(2))); // X.509 v3 = 2
        byte[] tbs = derSeq(
                version,
                derInteger(serial),
                sigAlgId,
                name,
                validity,
                name,
                spki,
                extensions);

        Signature signer = Signature.getInstance("SHA256withRSA");
        signer.initSign(privateKey);
        signer.update(tbs);
        byte[] sigBytes = signer.sign();

        return derSeq(tbs, sigAlgId, derBitString(sigBytes, 0));
    }

    private static byte[] derSeq(byte[]... items) throws IOException {
        return derTlv(0x30, concat(items));
    }

    private static byte[] derSet(byte[]... items) throws IOException {
        return derTlv(0x31, concat(items));
    }

    private static byte[] derExplicit(int tagNumber, byte[] content) throws IOException {
        return derTlv(0xA0 | (tagNumber & 0x1F), content);
    }

    private static byte[] derInteger(BigInteger value) throws IOException {
        return derTlv(0x02, value.toByteArray());
    }

    private static byte[] derBoolean(boolean value) throws IOException {
        return derTlv(0x01, new byte[]{(byte) (value ? 0xFF : 0x00)});
    }

    private static byte[] derNull() {
        return new byte[]{0x05, 0x00};
    }

    private static byte[] derOctetString(byte[] bytes) throws IOException {
        return derTlv(0x04, bytes);
    }

    private static byte[] derBitString(byte[] bytes, int unusedBits) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream(bytes.length + 1);
        bo.write(unusedBits & 0x07);
        bo.write(bytes);
        return derTlv(0x03, bo.toByteArray());
    }

    private static byte[] derUtf8String(String s) throws IOException {
        return derTlv(0x0C, s.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] derTime(Date date) throws IOException {
        Calendar cal = Calendar.getInstance(UTC);
        cal.setTime(date);
        int year = cal.get(Calendar.YEAR);
        if (year >= 1950 && year < 2050) {
            SimpleDateFormat fmt = new SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US);
            fmt.setTimeZone(UTC);
            return derTlv(0x17, fmt.format(date).getBytes(StandardCharsets.US_ASCII));
        }
        SimpleDateFormat fmt = new SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.US);
        fmt.setTimeZone(UTC);
        return derTlv(0x18, fmt.format(date).getBytes(StandardCharsets.US_ASCII));
    }

    private static byte[] derOid(int... arcs) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        bo.write(arcs[0] * 40 + arcs[1]);
        for (int i = 2; i < arcs.length; i++) {
            writeBase128(bo, arcs[i]);
        }
        return derTlv(0x06, bo.toByteArray());
    }

    private static void writeBase128(ByteArrayOutputStream out, int value) {
        if (value == 0) {
            out.write(0);
            return;
        }
        byte[] tmp = new byte[5];
        int pos = 5;
        int v = value;
        while (v > 0) {
            tmp[--pos] = (byte) (v & 0x7F);
            v >>>= 7;
        }
        for (int i = pos; i < 4; i++) {
            out.write((tmp[i] & 0x7F) | 0x80);
        }
        out.write(tmp[4] & 0x7F);
    }

    private static byte[] derTlv(int tag, byte[] content) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream(content.length + 6);
        bo.write(tag);
        writeDerLength(bo, content.length);
        bo.write(content);
        return bo.toByteArray();
    }

    private static void writeDerLength(ByteArrayOutputStream out, int length) {
        if (length < 0x80) {
            out.write(length);
            return;
        }
        int numBytes = 0;
        int tmp = length;
        while (tmp > 0) {
            numBytes++;
            tmp >>>= 8;
        }
        out.write(0x80 | numBytes);
        for (int i = numBytes - 1; i >= 0; i--) {
            out.write((length >>> (i * 8)) & 0xFF);
        }
    }

    private static byte[] concat(byte[]... parts) throws IOException {
        int total = 0;
        for (byte[] p : parts) total += p.length;
        ByteArrayOutputStream bo = new ByteArrayOutputStream(total);
        for (byte[] p : parts) bo.write(p);
        return bo.toByteArray();
    }
}
