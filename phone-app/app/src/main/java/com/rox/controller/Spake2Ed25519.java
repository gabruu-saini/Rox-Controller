package com.rox.controller;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Arrays;

/**
 * Pure-Java implementation of BoringSSL's {@code spake25519.cc} (SPAKE2 over Ed25519)
 * matching AOSP {@code packages/modules/adb/pairing_auth/pairing_auth.cpp} byte-for-byte.
 * Zero third-party dependencies (no Conscrypt, no BouncyCastle, no JNI).
 */
final class Spake2Ed25519 {
    enum Role {
        CLIENT, // spake2_role_alice ("adb pair client\0", masks with M, unmasks with N)
        SERVER  // spake2_role_bob   ("adb pair server\0", masks with N, unmasks with M)
    }

    /** Exact AOSP pairing_auth.cpp constants: sizeof() includes trailing NUL byte (16 bytes each). */
    static final byte[] CLIENT_NAME = "adb pair client\0".getBytes(StandardCharsets.US_ASCII);
    static final byte[] SERVER_NAME = "adb pair server\0".getBytes(StandardCharsets.US_ASCII);

    /** Field prime p = 2^255 - 19. */
    static final BigInteger P = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19));
    /** Prime subgroup order L = 2^252 + 27742317777372353535851937790883648493. */
    static final BigInteger L = BigInteger.ONE.shiftLeft(252)
            .add(new BigInteger("27742317777372353535851937790883648493"));
    private static final BigInteger TWO = BigInteger.valueOf(2);
    /** Twisted Edwards constant d = -121665 / 121666 mod p. */
    static final BigInteger D = BigInteger.valueOf(-121665)
            .multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P);
    private static final BigInteger D2 = D.multiply(TWO).mod(P);
    private static final BigInteger SQRT_M1 = TWO.modPow(P.subtract(BigInteger.ONE).shiftRight(2), P);
    private static final BigInteger P_MINUS_5_OVER_8 = P.subtract(BigInteger.valueOf(5)).shiftRight(3);

    /** BoringSSL spake25519.cc exact encoded M and N points (NOT RFC 9382 points). */
    static final String ENCODED_M_HEX = "5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e";
    static final String ENCODED_N_HEX = "10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778";

    private static final BigInteger BX = new BigInteger(
            "15112221349535400772501151409588531511454012693041857206046113283949847762202");
    private static final BigInteger BY = BigInteger.valueOf(4)
            .multiply(BigInteger.valueOf(5).modInverse(P)).mod(P);

    static final Point IDENTITY = new Point(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO);
    static final Point BASE = new Point(BX, BY, BigInteger.ONE, BX.multiply(BY).mod(P));
    static final Point POINT_M = decodePoint(hexToBytes(ENCODED_M_HEX));
    static final Point POINT_N = decodePoint(hexToBytes(ENCODED_N_HEX));

    private static final SecureRandom RNG = new SecureRandom();

    /** Extended twisted Edwards coordinates (X:Y:Z:T) with x=X/Z, y=Y/Z, x*y=T/Z. */
    static final class Point {
        final BigInteger x;
        final BigInteger y;
        final BigInteger z;
        final BigInteger t;

        Point(BigInteger x, BigInteger y, BigInteger z, BigInteger t) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.t = t;
        }
    }

    private final Role role;
    private final byte[] myName;
    private final byte[] theirName;
    private BigInteger privateScalar;
    private BigInteger passwordScalar;
    private byte[] passwordHash;
    private byte[] myMsg;
    private boolean processed;

    Spake2Ed25519(Role role) {
        if (role == null) throw new IllegalArgumentException("Role is required");
        this.role = role;
        if (role == Role.CLIENT) {
            this.myName = CLIENT_NAME;
            this.theirName = SERVER_NAME;
        } else {
            this.myName = SERVER_NAME;
            this.theirName = CLIENT_NAME;
        }
    }

    /** Generates the 32-byte SPAKE2 public share for this peer using {@code password}. */
    byte[] generateMessage(byte[] password) {
        byte[] rand = new byte[64];
        RNG.nextBytes(rand);
        try {
            return generateMessage(password, rand);
        } finally {
            Arrays.fill(rand, (byte) 0);
        }
    }

    /** Deterministic overload for unit testing with caller-supplied 64-byte randomness. */
    byte[] generateMessage(byte[] password, byte[] random64) {
        if (myMsg != null) {
            throw new IllegalStateException("generateMessage() already called");
        }
        if (password == null || password.length == 0) {
            throw new IllegalArgumentException("Password must not be empty");
        }
        if (random64 == null || random64.length != 64) {
            throw new IllegalArgumentException("Random seed must be 64 bytes");
        }

        // BoringSSL: x25519_sc_reduce(rand64); left_shift_3(rand64);
        this.privateScalar = fromLittleEndian(random64).mod(L).shiftLeft(3);
        Point pubShare = scalarMult(BASE, this.privateScalar);

        // BoringSSL: password_hash = SHA-512(password), password_scalar = hack(reduce(password_hash))
        this.passwordHash = sha512(password);
        this.passwordScalar = computeBoringSslPasswordScalar(this.passwordHash);

        Point maskBase = (role == Role.CLIENT) ? POINT_M : POINT_N;
        Point mask = scalarMult(maskBase, this.passwordScalar);
        Point blinded = add(pubShare, mask);
        this.myMsg = encodePoint(blinded);
        return this.myMsg.clone();
    }

    /** Processes the peer's 32-byte SPAKE2 share and returns the 64-byte shared key material. */
    byte[] processMessage(byte[] theirMsg) {
        if (myMsg == null || processed) {
            throw new IllegalStateException("Invalid SPAKE2 state");
        }
        processed = true;
        if (theirMsg == null || theirMsg.length != 32) {
            return null;
        }
        Point peerBlinded = decodePointOrNull(theirMsg);
        if (peerBlinded == null) {
            return null;
        }

        Point peerMaskBase = (role == Role.CLIENT) ? POINT_N : POINT_M;
        Point peerMask = scalarMult(peerMaskBase, passwordScalar);
        Point peerUnmasked = sub(peerBlinded, peerMask);
        Point sharedPoint = scalarMult(peerUnmasked, privateScalar);
        byte[] sharedEncoded = encodePoint(sharedPoint);

        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-512");
            if (role == Role.CLIENT) {
                updateWithLengthPrefix(sha, myName);
                updateWithLengthPrefix(sha, theirName);
                updateWithLengthPrefix(sha, myMsg);
                updateWithLengthPrefix(sha, theirMsg);
            } else {
                updateWithLengthPrefix(sha, theirName);
                updateWithLengthPrefix(sha, myName);
                updateWithLengthPrefix(sha, theirMsg);
                updateWithLengthPrefix(sha, myMsg);
            }
            updateWithLengthPrefix(sha, sharedEncoded);
            updateWithLengthPrefix(sha, passwordHash);
            return sha.digest();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-512 unavailable", e);
        } finally {
            Arrays.fill(sharedEncoded, (byte) 0);
        }
    }

    void destroy() {
        if (passwordHash != null) Arrays.fill(passwordHash, (byte) 0);
        if (myMsg != null) Arrays.fill(myMsg, (byte) 0);
        passwordHash = null;
        myMsg = null;
        privateScalar = null;
        passwordScalar = null;
    }

    /**
     * Exact match to BoringSSL {@code spake25519.cc:402-432}:
     * starts from {@code h(password) mod L}, then adds {@code L}, {@code 2L}, {@code 4L}
     * conditionally to clear the bottom 3 bits so the scalar is divisible by 8.
     */
    static BigInteger computeBoringSslPasswordScalar(byte[] sha512Hash) {
        BigInteger s = fromLittleEndian(sha512Hash).mod(L);
        if (s.testBit(0)) s = s.add(L);
        if (s.testBit(1)) s = s.add(L.shiftLeft(1));
        if (s.testBit(2)) s = s.add(L.shiftLeft(2));
        if ((s.intValue() & 7) != 0) {
            throw new IllegalStateException("Password scalar cofactor clearing failed");
        }
        return s;
    }

    static void updateWithLengthPrefix(MessageDigest sha, byte[] data) {
        byte[] lenLe = new byte[8];
        long len = data.length;
        for (int i = 0; i < 8; i++) {
            lenLe[i] = (byte) (len & 0xFFL);
            len >>>= 8;
        }
        sha.update(lenLe);
        sha.update(data);
    }

    static boolean isOnCurve(Point pt) {
        if (pt == null || pt.z.signum() == 0) return false;
        BigInteger zInv = pt.z.modInverse(P);
        BigInteger x = pt.x.multiply(zInv).mod(P);
        BigInteger y = pt.y.multiply(zInv).mod(P);
        BigInteger x2 = x.multiply(x).mod(P);
        BigInteger y2 = y.multiply(y).mod(P);
        // Twisted Edwards: -x^2 + y^2 == 1 + d * x^2 * y^2 (mod p)
        BigInteger lhs = y2.subtract(x2).mod(P);
        BigInteger rhs = BigInteger.ONE.add(D.multiply(x2).mod(P).multiply(y2)).mod(P);
        return lhs.equals(rhs);
    }

    static Point add(Point p1, Point p2) {
        BigInteger a = p1.y.subtract(p1.x).multiply(p2.y.subtract(p2.x)).mod(P);
        BigInteger b = p1.y.add(p1.x).multiply(p2.y.add(p2.x)).mod(P);
        BigInteger c = p1.t.multiply(D2).mod(P).multiply(p2.t).mod(P);
        BigInteger d = p1.z.multiply(TWO).mod(P).multiply(p2.z).mod(P);
        BigInteger e = b.subtract(a).mod(P);
        BigInteger f = d.subtract(c).mod(P);
        BigInteger g = d.add(c).mod(P);
        BigInteger h = b.add(a).mod(P);
        return new Point(
                e.multiply(f).mod(P),
                g.multiply(h).mod(P),
                f.multiply(g).mod(P),
                e.multiply(h).mod(P));
    }

    static Point sub(Point p1, Point p2) {
        Point neg = new Point(p2.x.negate().mod(P), p2.y, p2.z, p2.t.negate().mod(P));
        return add(p1, neg);
    }

    static Point scalarMult(Point base, BigInteger scalar) {
        if (scalar.signum() == 0) return IDENTITY;
        Point result = IDENTITY;
        Point addend = base;
        int bitLen = scalar.bitLength();
        for (int i = 0; i < bitLen; i++) {
            if (scalar.testBit(i)) {
                result = add(result, addend);
            }
            if (i + 1 < bitLen) {
                addend = add(addend, addend);
            }
        }
        return result;
    }

    static byte[] encodePoint(Point pt) {
        BigInteger zInv = pt.z.modInverse(P);
        BigInteger x = pt.x.multiply(zInv).mod(P);
        BigInteger y = pt.y.multiply(zInv).mod(P);
        byte[] out = toLittleEndian32(y);
        if (x.testBit(0)) {
            out[31] |= (byte) 0x80;
        }
        return out;
    }

    static Point decodePoint(byte[] enc) {
        Point pt = decodePointOrNull(enc);
        if (pt == null) {
            throw new IllegalArgumentException("Invalid Ed25519 point encoding");
        }
        return pt;
    }

    static Point decodePointOrNull(byte[] enc) {
        if (enc == null || enc.length != 32) return null;
        int sign = (enc[31] >>> 7) & 1;
        byte[] copy = enc.clone();
        copy[31] &= 0x7F;
        BigInteger y = fromLittleEndian(copy);
        if (y.compareTo(P) >= 0) return null;

        BigInteger y2 = y.multiply(y).mod(P);
        BigInteger u = y2.subtract(BigInteger.ONE).mod(P);
        BigInteger v = D.multiply(y2).add(BigInteger.ONE).mod(P);
        BigInteger v3 = v.pow(3).mod(P);
        BigInteger v7 = v3.multiply(v3).mod(P).multiply(v).mod(P);
        BigInteger x = u.multiply(v3).mod(P)
                .multiply(u.multiply(v7).mod(P).modPow(P_MINUS_5_OVER_8, P)).mod(P);

        BigInteger vx2 = v.multiply(x).mod(P).multiply(x).mod(P);
        if (!vx2.equals(u)) {
            if (vx2.equals(u.negate().mod(P))) {
                x = x.multiply(SQRT_M1).mod(P);
            } else {
                return null;
            }
        }
        if (x.signum() == 0 && sign == 1) return null;
        if ((x.intValue() & 1) != sign) {
            x = P.subtract(x);
        }
        Point pt = new Point(x, y, BigInteger.ONE, x.multiply(y).mod(P));
        return isOnCurve(pt) ? pt : null;
    }

    static BigInteger fromLittleEndian(byte[] le) {
        byte[] be = new byte[le.length];
        for (int i = 0; i < le.length; i++) {
            be[i] = le[le.length - 1 - i];
        }
        return new BigInteger(1, be);
    }

    static byte[] toLittleEndian32(BigInteger value) {
        byte[] be = value.toByteArray();
        byte[] le = new byte[32];
        for (int i = 0; i < 32; i++) {
            int beIdx = be.length - 1 - i;
            if (beIdx >= 0) {
                le[i] = be[beIdx];
            }
        }
        return le;
    }

    static byte[] hexToBytes(String hex) {
        int len = hex.length();
        byte[] out = new byte[len / 2];
        for (int i = 0; i < len; i += 2) {
            out[i / 2] = (byte) ((Character.digit(hex.charAt(i), 16) << 4)
                    + Character.digit(hex.charAt(i + 1), 16));
        }
        return out;
    }

    private static byte[] sha512(byte[] input) {
        try {
            return MessageDigest.getInstance("SHA-512").digest(input);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-512 unavailable", e);
        }
    }

    static byte[] concat(byte[] a, byte[] b) {
        ByteArrayOutputStream bo = new ByteArrayOutputStream(a.length + b.length);
        bo.write(a, 0, a.length);
        bo.write(b, 0, b.length);
        return bo.toByteArray();
    }
}
