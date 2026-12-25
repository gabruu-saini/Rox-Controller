package com.rox.controller;

import org.junit.Test;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class Spake2Ed25519Test {

    @Test
    public void boringSslConstantsAndPointsMatchUpstreamExactly() {
        // Exact decimal coordinates from BoringSSL crypto/curve25519/spake25519.cc lines 38-50
        BigInteger expectedNx = new BigInteger(
                "49918732221787544735331783592030787422991506689877079631459872391322455579424");
        BigInteger expectedNy = new BigInteger(
                "54629554431565467720832445949441049581317094546788069926228343916274969994000");
        BigInteger expectedMx = new BigInteger(
                "31406539342727633121250288103050113562375374900226415211311216773867585644232");
        BigInteger expectedMy = new BigInteger(
                "21177308356423958466833845032658859666296341766942662650232962324899758529114");

        assertTrue(Spake2Ed25519.isOnCurve(Spake2Ed25519.BASE));
        assertTrue(Spake2Ed25519.isOnCurve(Spake2Ed25519.POINT_M));
        assertTrue(Spake2Ed25519.isOnCurve(Spake2Ed25519.POINT_N));

        assertEquals(expectedMx, Spake2Ed25519.POINT_M.x);
        assertEquals(expectedMy, Spake2Ed25519.POINT_M.y);
        assertEquals(expectedNx, Spake2Ed25519.POINT_N.x);
        assertEquals(expectedNy, Spake2Ed25519.POINT_N.y);

        // Round-trip encoding matches exact BoringSSL hex
        assertArrayEquals(
                Spake2Ed25519.hexToBytes(Spake2Ed25519.ENCODED_M_HEX),
                Spake2Ed25519.encodePoint(Spake2Ed25519.POINT_M));
        assertArrayEquals(
                Spake2Ed25519.hexToBytes(Spake2Ed25519.ENCODED_N_HEX),
                Spake2Ed25519.encodePoint(Spake2Ed25519.POINT_N));

        // L * B == identity
        Spake2Ed25519.Point lb = Spake2Ed25519.scalarMult(Spake2Ed25519.BASE, Spake2Ed25519.L);
        assertArrayEquals(
                Spake2Ed25519.encodePoint(Spake2Ed25519.IDENTITY),
                Spake2Ed25519.encodePoint(lb));

        // AOSP pairing_auth.cpp exact names including trailing NUL byte (16 bytes each)
        assertEquals(16, Spake2Ed25519.CLIENT_NAME.length);
        assertEquals(16, Spake2Ed25519.SERVER_NAME.length);
        assertEquals(0, Spake2Ed25519.CLIENT_NAME[15]);
        assertEquals(0, Spake2Ed25519.SERVER_NAME[15]);
    }

    @Test
    public void boringSslPasswordScalarClearsCofactorAndPreservesCongruence() throws Exception {
        MessageDigest sha = MessageDigest.getInstance("SHA-512");
        for (String pw : new String[]{"123456", "000000", "999999", "adb-test-password"}) {
            byte[] h = sha.digest(pw.getBytes(StandardCharsets.UTF_8));
            BigInteger s = Spake2Ed25519.computeBoringSslPasswordScalar(h);
            assertEquals("Must be divisible by 8", 0, s.and(BigInteger.valueOf(7)).intValue());
            assertEquals("Must remain congruent mod L",
                    Spake2Ed25519.fromLittleEndian(h).mod(Spake2Ed25519.L),
                    s.mod(Spake2Ed25519.L));
        }
    }

    @Test
    public void aliceAndBobDeriveIdenticalKeyAndRejectWrongPassword() {
        byte[] pw = "482910exported-material-padding".getBytes(StandardCharsets.UTF_8);
        byte[] wrongPw = "482911exported-material-padding".getBytes(StandardCharsets.UTF_8);

        byte[] seedA = new byte[64];
        byte[] seedB = new byte[64];
        Arrays.fill(seedA, (byte) 0x2A);
        Arrays.fill(seedB, (byte) 0x5C);

        Spake2Ed25519 alice = new Spake2Ed25519(Spake2Ed25519.Role.CLIENT);
        Spake2Ed25519 bob = new Spake2Ed25519(Spake2Ed25519.Role.SERVER);
        byte[] msgA = alice.generateMessage(pw, seedA);
        byte[] msgB = bob.generateMessage(pw, seedB);
        assertEquals(32, msgA.length);
        assertEquals(32, msgB.length);

        byte[] keyA = alice.processMessage(msgB);
        byte[] keyB = bob.processMessage(msgA);
        assertNotNull(keyA);
        assertNotNull(keyB);
        assertEquals(64, keyA.length);
        assertArrayEquals("Alice and Bob must agree on exact 64-byte SPAKE2 key", keyA, keyB);

        // Wrong password yields completely different shared secret
        Spake2Ed25519 badBob = new Spake2Ed25519(Spake2Ed25519.Role.SERVER);
        byte[] badMsgB = badBob.generateMessage(wrongPw, seedB);
        Spake2Ed25519 alice2 = new Spake2Ed25519(Spake2Ed25519.Role.CLIENT);
        byte[] msgA2 = alice2.generateMessage(pw, seedA);
        byte[] k1 = alice2.processMessage(badMsgB);
        byte[] k2 = badBob.processMessage(msgA2);
        assertFalse(Arrays.equals(k1, k2));

        // Rejects invalid length / off-curve bytes
        Spake2Ed25519 alice3 = new Spake2Ed25519(Spake2Ed25519.Role.CLIENT);
        alice3.generateMessage(pw, seedA);
        assertNull(alice3.processMessage(new byte[10]));
    }
}
