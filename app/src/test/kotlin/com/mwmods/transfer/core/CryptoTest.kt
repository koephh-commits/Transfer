// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.security.GeneralSecurityException
import java.util.Random
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

class CryptoTest {

    private fun key(seed: Int): SecretKey = SecretKeySpec(ByteArray(32) { (it + seed).toByte() }, "AES")

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    private fun randomBytes(n: Int, seed: Long): ByteArray = ByteArray(n).also { Random(seed).nextBytes(it) }

    private fun encrypt(k: SecretKey, vararg chunks: ByteArray): List<ByteArray> {
        // one record per chunk (flush after each) -> returns the records separately
        val records = ArrayList<ByteArray>()
        val sink = ByteArrayOutputStream()
        val out = SecureOutputStream(sink, k)
        for (c in chunks) {
            out.write(c, 0, c.size)
            out.flush()
            records.add(sink.toByteArray())
            sink.reset()
        }
        return records
    }

    private fun decryptAll(k: SecretKey, raw: ByteArray): ByteArray = SecureInputStream(ByteArrayInputStream(raw), k).readBytes()

    @Test
    fun hkdf_matches_rfc5869_testCase1() {
        val ikm = ByteArray(22) { 0x0b }
        val salt = ByteArray(13) { it.toByte() }
        val info = ByteArray(10) { (0xf0 + it).toByte() }
        val okm = Hkdf.expand(Hkdf.extract(salt, ikm), info, 42)
        assertEquals("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865", hex(okm))
    }

    @Test
    fun ecdh_bothSidesAgree_and_badPointsAreRejected() {
        val a = Ephemeral.generate()
        val b = Ephemeral.generate()
        assertEquals(64, a.publicBytes().size)
        assertArrayEquals(a.agree(b.publicBytes()), b.agree(a.publicBytes()))

        for (bad in listOf(ByteArray(64), ByteArray(64) { 1 }, ByteArray(10))) {
            try {
                a.agree(bad)
                fail("a point that is not on P-256 must be rejected")
            } catch (e: GeneralSecurityException) {
                // expected
            }
        }
    }

    @Test
    fun sessionKeys_match_only_with_the_same_code() {
        val a = Ephemeral.generate()
        val b = Ephemeral.generate()
        val code = Protocol.newToken()
        val ka = SessionKeys.derive(a, b.publicBytes(), a.publicBytes(), b.publicBytes(), code)
        val kb = SessionKeys.derive(b, a.publicBytes(), a.publicBytes(), b.publicBytes(), code)
        val kw = SessionKeys.derive(b, a.publicBytes(), a.publicBytes(), b.publicBytes(), Protocol.newToken())

        assertArrayEquals(ka.clientToServer.encoded, kb.clientToServer.encoded)
        assertArrayEquals(ka.serverToClient.encoded, kb.serverToClient.encoded)
        assertFalse(ka.clientToServer.encoded.contentEquals(ka.serverToClient.encoded))
        assertFalse(ka.clientToServer.encoded.contentEquals(kw.clientToServer.encoded))
    }

    @Test
    fun secureStream_roundTrip_with_odd_chunk_sizes_and_hides_plaintext() {
        val k = key(1)
        val marker = ByteArray(2_000) { 0x41 }
        val payload = marker + randomBytes(200_001, 7)

        val sink = ByteArrayOutputStream()
        val out = SecureOutputStream(sink, k)
        var pos = 0
        val sizes = intArrayOf(1, 7, 4096, 65_535, 65_536, 100_000, 3)
        var i = 0
        while (pos < payload.size) {
            val n = minOf(sizes[i++ % sizes.size], payload.size - pos)
            out.write(payload, pos, n)
            pos += n
        }
        out.flush()
        val raw = sink.toByteArray()

        assertArrayEquals(payload, decryptAll(k, raw))

        // the 2000 repeated 'A' bytes must not show up in the wire bytes
        var run = 0
        var longest = 0
        for (b in raw) {
            run = if (b == 0x41.toByte()) run + 1 else 0
            if (run > longest) longest = run
        }
        assertTrue("plaintext pattern visible on the wire", longest < 16)
    }

    @Test
    fun tamperedWrongKeyAndHeader_areRejected() {
        val k = key(1)
        val raw = encrypt(k, randomBytes(1_000, 3))[0]

        val flipped = raw.clone().also { it[50] = (it[50].toInt() xor 1).toByte() }
        try {
            decryptAll(k, flipped)
            fail("modified ciphertext must be rejected")
        } catch (e: SecureChannelException) {
            // expected
        }

        try {
            decryptAll(key(2), raw)
            fail("wrong key must be rejected")
        } catch (e: SecureChannelException) {
            // expected
        }

        val header = raw.clone().also { it[3] = (it[3].toInt() xor 1).toByte() }
        try {
            decryptAll(k, header)
            fail("modified length header must be rejected")
        } catch (e: IOException) {
            // expected: bad length, short read, or authentication failure
        }
    }

    @Test
    fun reorderedReplayedDroppedAndTruncatedRecords_areRejected() {
        val k = key(1)
        val records = encrypt(k, randomBytes(500, 1), randomBytes(600, 2), randomBytes(700, 3))
        val a = records[0]
        val b = records[1]
        val c = records[2]

        fun mustFail(raw: ByteArray, why: String) {
            try {
                decryptAll(k, raw)
                fail(why)
            } catch (e: IOException) {
                // expected
            }
        }

        mustFail(b + a + c, "reordered records")
        mustFail(a + a + b, "replayed record")
        mustFail(a + c, "dropped record")
        mustFail(a.copyOf(a.size - 5), "truncated record")

        // a clean cut exactly at a record boundary reads as end-of-stream here; the protocol layer
        // catches that (END marker, per-file sizes), see the loopback tests.
        assertEquals(a.size - 4 - 16, decryptAll(k, a).size)
    }

    @Test
    fun truncatedMidRecord_isEof() {
        val k = key(1)
        val raw = encrypt(k, randomBytes(500, 1))[0]
        try {
            decryptAll(k, raw.copyOf(raw.size / 2))
            fail("cut record must fail")
        } catch (e: EOFException) {
            // expected
        }
    }
}
