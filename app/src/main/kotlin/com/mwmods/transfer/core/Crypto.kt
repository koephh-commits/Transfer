// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.core

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/*
 * Security model
 *  - The session code in the QR (128 random bits) is a pre-shared secret. It is never transmitted.
 *  - Every session also does an ephemeral ECDH (P-256), so recorded traffic cannot be decrypted later,
 *    even if someone photographs the QR afterwards (forward secrecy).
 *  - Keys = HKDF-SHA256(ECDH secret || code, salt = hash of the handshake). Someone in the middle who
 *    does not know the code ends up with different keys and is rejected by the first AES-GCM record.
 *  - Only primitives available on Android 5.0+ (API 21) are used: EC/ECDH P-256, AES-GCM, HMAC-SHA256.
 *  - Whoever holds the QR code while the session is open can still join: treat the QR like a password.
 */

/** Authentication or integrity failure on the encrypted channel (tampering or wrong keys). */
class SecureChannelException(message: String) : IOException(message)

// ---------------------------------------------------------------- HKDF (RFC 5869, SHA-256)

internal object Hkdf {
    private const val HMAC = "HmacSHA256"

    private fun hmac(key: ByteArray, vararg parts: ByteArray): ByteArray {
        val mac = Mac.getInstance(HMAC)
        mac.init(SecretKeySpec(key, HMAC))
        for (p in parts) mac.update(p)
        return mac.doFinal()
    }

    fun extract(salt: ByteArray, ikm: ByteArray): ByteArray = hmac(salt, ikm)

    fun expand(prk: ByteArray, info: ByteArray, length: Int): ByteArray {
        val out = ByteArray(length)
        var previous = ByteArray(0)
        var pos = 0
        var counter = 1
        while (pos < length) {
            previous = hmac(prk, previous, info, byteArrayOf(counter.toByte()))
            val n = minOf(previous.size, length - pos)
            System.arraycopy(previous, 0, out, pos, n)
            pos += n
            counter++
        }
        return out
    }
}

// ---------------------------------------------------------------- ephemeral ECDH (P-256)

internal class Ephemeral private constructor(
    private val privateKey: PrivateKey,
    private val publicKey: ECPublicKey
) {
    private val params: ECParameterSpec = publicKey.params

    /** X || Y, 32 bytes each (64 total). */
    fun publicBytes(): ByteArray {
        val w = publicKey.w
        return w.affineX.toFixed32() + w.affineY.toFixed32()
    }

    /**
     * Returns the 32-byte ECDH secret. The peer's point is checked to be on P-256 first
     * (protects against invalid-curve attacks). Throws GeneralSecurityException otherwise.
     */
    fun agree(peer: ByteArray): ByteArray {
        if (peer.size != 64) throw GeneralSecurityException("Bad public key length")
        val x = BigInteger(1, peer.copyOfRange(0, 32))
        val y = BigInteger(1, peer.copyOfRange(32, 64))
        if (!isOnCurve(x, y)) throw GeneralSecurityException("Peer public key is not on the curve")
        val peerKey = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), params))
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(privateKey)
        agreement.doPhase(peerKey, true)
        return agreement.generateSecret()
    }

    private fun isOnCurve(x: BigInteger, y: BigInteger): Boolean {
        val curve = params.curve
        val p = (curve.field as ECFieldFp).p
        if (x.signum() < 0 || y.signum() < 0 || x >= p || y >= p) return false
        val left = y.multiply(y).mod(p)
        val right = x.pow(3).add(curve.a.multiply(x)).add(curve.b).mod(p)
        return left == right
    }

    companion object {
        fun generate(): Ephemeral {
            val generator = KeyPairGenerator.getInstance("EC")
            generator.initialize(ECGenParameterSpec("secp256r1"))
            val pair = generator.generateKeyPair()
            return Ephemeral(pair.private, pair.public as ECPublicKey)
        }
    }
}

private fun BigInteger.toFixed32(): ByteArray {
    val raw = toByteArray()                       // may carry a leading 0x00 sign byte
    val out = ByteArray(32)
    val start = if (raw.size > 32) raw.size - 32 else 0
    val count = raw.size - start
    System.arraycopy(raw, start, out, 32 - count, count)
    return out
}

// ---------------------------------------------------------------- session keys

internal class SessionKeys(val clientToServer: SecretKey, val serverToClient: SecretKey) {
    companion object {
        fun derive(
            own: Ephemeral,
            peerPublic: ByteArray,
            clientPublic: ByteArray,
            serverPublic: ByteArray,
            code: String
        ): SessionKeys {
            val shared = own.agree(peerPublic)
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update("mwtransfer v2".toByteArray(Charsets.UTF_8))
            digest.update(clientPublic)
            digest.update(serverPublic)
            val transcript = digest.digest()

            val prk = Hkdf.extract(transcript, shared + code.toByteArray(Charsets.UTF_8))
            return SessionKeys(
                SecretKeySpec(Hkdf.expand(prk, "mwtransfer c2s".toByteArray(Charsets.UTF_8), 32), "AES"),
                SecretKeySpec(Hkdf.expand(prk, "mwtransfer s2c".toByteArray(Charsets.UTF_8), 32), "AES")
            )
        }
    }
}

// ---------------------------------------------------------------- encrypted record streams

private const val MAX_PLAIN = 64 * 1024
private const val TAG_BYTES = 16
private const val HEADER_BYTES = 4

private fun fillIv(iv: ByteArray, counter: Long) {
    // 4 zero bytes || 8-byte big-endian record counter. Keys are per direction, so no IV is reused.
    for (i in 0 until 8) iv[11 - i] = (counter ushr (8 * i)).toByte()
}

/**
 * Buffers up to 64 KB, then emits one record: [int length][ciphertext + 16-byte GCM tag].
 * The length is authenticated as AAD, the record counter is part of the nonce, so dropped,
 * reordered, replayed or modified records all fail authentication.
 * flush() emits the pending partial record: call it before waiting for the other side.
 */
internal class SecureOutputStream(
    private val out: OutputStream,
    private val key: SecretKey
) : OutputStream() {
    private val plain = ByteArray(MAX_PLAIN)
    private var plainLen = 0
    private val frame = ByteArray(HEADER_BYTES + MAX_PLAIN + TAG_BYTES)
    private val iv = ByteArray(12)
    private val cipher: Cipher = Cipher.getInstance("AES/GCM/NoPadding")
    private var counter = 0L

    override fun write(b: Int) {
        plain[plainLen++] = b.toByte()
        if (plainLen == MAX_PLAIN) emitRecord()
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        var offset = off
        var left = len
        while (left > 0) {
            val n = minOf(left, MAX_PLAIN - plainLen)
            System.arraycopy(b, offset, plain, plainLen, n)
            plainLen += n
            offset += n
            left -= n
            if (plainLen == MAX_PLAIN) emitRecord()
        }
    }

    override fun flush() {
        if (plainLen > 0) emitRecord()
        out.flush()
    }

    override fun close() {
        try {
            flush()
        } finally {
            out.close()
        }
    }

    private fun emitRecord() {
        val ciphertextLen = plainLen + TAG_BYTES
        frame[0] = (ciphertextLen ushr 24).toByte()
        frame[1] = (ciphertextLen ushr 16).toByte()
        frame[2] = (ciphertextLen ushr 8).toByte()
        frame[3] = ciphertextLen.toByte()

        fillIv(iv, counter++)
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BYTES * 8, iv))
        cipher.updateAAD(frame, 0, HEADER_BYTES)
        cipher.doFinal(plain, 0, plainLen, frame, HEADER_BYTES)

        out.write(frame, 0, HEADER_BYTES + ciphertextLen)   // one write per record
        plainLen = 0
    }
}

internal class SecureInputStream(
    private val inp: InputStream,
    private val key: SecretKey
) : InputStream() {
    private val header = ByteArray(HEADER_BYTES)
    private val ciphertext = ByteArray(MAX_PLAIN + TAG_BYTES)
    private val plain = ByteArray(MAX_PLAIN)
    private var plainPos = 0
    private var plainLen = 0
    private val iv = ByteArray(12)
    private val cipher: Cipher = Cipher.getInstance("AES/GCM/NoPadding")
    private var counter = 0L

    override fun read(): Int {
        while (plainPos == plainLen) {
            if (!nextRecord()) return -1
        }
        return plain[plainPos++].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        while (plainPos == plainLen) {
            if (!nextRecord()) return -1
        }
        val n = minOf(len, plainLen - plainPos)
        System.arraycopy(plain, plainPos, b, off, n)
        plainPos += n
        return n
    }

    override fun available(): Int = plainLen - plainPos

    /** Something is waiting to be read (decrypted already, or still on the wire): lets a sender look for a message without blocking. */
    fun hasPending(): Boolean = plainLen > plainPos || inp.available() > 0

    /**
     * Waits for something to read, for as long as the socket's timeout allows (the caller sets it short): true = there is
     * something, or the other side closed (the next read says so). false = nothing came in time. Unlike [hasPending] this
     * notices a closed connection, which looks like "nothing to read" to available().
     */
    fun peek(): Boolean {
        if (plainLen > plainPos) return true
        if (!inp.markSupported()) return inp.available() > 0
        inp.mark(1)
        return try {
            val b = inp.read()
            if (b >= 0) inp.reset()
            true
        } catch (e: java.net.SocketTimeoutException) {
            false
        }
    }

    /** false = clean end of stream exactly at a record boundary. */
    private fun nextRecord(): Boolean {
        val first = inp.read()
        if (first < 0) return false
        header[0] = first.toByte()
        readFully(header, 1, HEADER_BYTES - 1)
        val ciphertextLen = ((header[0].toInt() and 0xFF) shl 24) or
            ((header[1].toInt() and 0xFF) shl 16) or
            ((header[2].toInt() and 0xFF) shl 8) or
            (header[3].toInt() and 0xFF)
        if (ciphertextLen < TAG_BYTES || ciphertextLen > MAX_PLAIN + TAG_BYTES) {
            throw SecureChannelException("Bad record length")
        }
        readFully(ciphertext, 0, ciphertextLen)

        fillIv(iv, counter++)
        try {
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BYTES * 8, iv))
            cipher.updateAAD(header, 0, HEADER_BYTES)
            plainLen = cipher.doFinal(ciphertext, 0, ciphertextLen, plain, 0)
        } catch (e: GeneralSecurityException) {
            plainLen = 0
            throw SecureChannelException("Authentication failed (wrong code or tampered data)")
        }
        plainPos = 0
        return true
    }

    private fun readFully(buf: ByteArray, off: Int, len: Int) {
        var done = 0
        while (done < len) {
            val n = inp.read(buf, off + done, len - done)
            if (n < 0) throw EOFException("Connection closed inside a record")
            done += n
        }
    }

    override fun close() = inp.close()
}

// ---------------------------------------------------------------- handshake

internal class SecureStreams(
    val input: DataInputStream,
    val output: DataOutputStream,
    private val pending: () -> Boolean = { false },
    private val peeker: () -> Boolean = { false }
) {
    /** True when the other side has sent something that can be read right now (never blocks). */
    fun hasIncoming(): Boolean = pending()

    /**
     * Waits for the other side to say something or to close the connection, at most [waitMs]: true = a read will not
     * wait (it returns data). Throws EOFException when the connection was closed. Sets the socket's timeout while it waits.
     */
    fun awaitIncoming(sock: java.net.Socket, waitMs: Int): Boolean {
        if (pending()) return true
        val before = sock.soTimeout
        sock.soTimeout = waitMs
        try {
            if (!peeker()) return false
        } finally {
            sock.soTimeout = before
        }
        if (!pending()) throw java.io.EOFException("The other phone closed the connection")   // woke up, yet nothing to read: it is gone
        return true
    }
}

internal object Handshake {
    /**
     * Receiver side. [rawIn] must be the SAME buffered stream used for everything afterwards,
     * so no bytes read ahead are lost. A wrong code surfaces as HandshakeException.
     */
    fun asClient(rawIn: InputStream, rawOut: OutputStream, code: String): SecureStreams {
        val plainIn = DataInputStream(rawIn)
        val plainOut = DataOutputStream(rawOut)
        val ephemeral = Ephemeral.generate()
        val clientPublic = ephemeral.publicBytes()

        plainOut.writeInt(Protocol.MAGIC)
        plainOut.writeByte(Protocol.VERSION)
        plainOut.write(clientPublic)
        plainOut.flush()

        when (plainIn.readUnsignedByte()) {
            Protocol.STATUS_OK -> Unit
            Protocol.STATUS_BAD_VERSION -> throw VersionMismatchException()
            else -> throw HandshakeException("Unexpected reply from sender")
        }
        val serverPublic = ByteArray(64)
        plainIn.readFully(serverPublic)

        val keys = try {
            SessionKeys.derive(ephemeral, serverPublic, clientPublic, serverPublic, code)
        } catch (e: GeneralSecurityException) {
            throw HandshakeException("Invalid key from sender")
        }
        val secureIn = SecureInputStream(rawIn, keys.serverToClient)
        val input = DataInputStream(secureIn)
        val output = DataOutputStream(SecureOutputStream(rawOut, keys.clientToServer))

        // First encrypted message: proves we know the code. A sender that does not accept it just hangs up.
        output.writeInt(Protocol.MAGIC)
        output.flush()
        try {
            if (input.readInt() != Protocol.MAGIC) throw HandshakeException("Sender did not authenticate")
        } catch (e: HandshakeException) {
            throw e
        } catch (e: IOException) {
            throw HandshakeException("Wrong code or the sender rejected the connection")
        }
        return SecureStreams(input, output, { secureIn.hasPending() }, { secureIn.peek() })
    }

    /** Sender side. Any failure here is a HandshakeException: the caller drops the socket and keeps listening. */
    fun asServer(rawIn: InputStream, rawOut: OutputStream, code: String): SecureStreams {
        val plainIn = DataInputStream(rawIn)
        val plainOut = DataOutputStream(rawOut)
        val clientPublic = ByteArray(64)
        try {
            if (plainIn.readInt() != Protocol.MAGIC) throw HandshakeException("Bad magic")
            if (plainIn.readUnsignedByte() != Protocol.VERSION) {
                plainOut.writeByte(Protocol.STATUS_BAD_VERSION)
                plainOut.flush()
                throw HandshakeException("Version mismatch")
            }
            plainIn.readFully(clientPublic)
        } catch (e: HandshakeException) {
            throw e
        } catch (e: IOException) {
            throw HandshakeException("Handshake failed: ${e.message}")
        }

        val ephemeral = Ephemeral.generate()
        val serverPublic = ephemeral.publicBytes()
        val keys = try {
            SessionKeys.derive(ephemeral, clientPublic, clientPublic, serverPublic, code)
        } catch (e: GeneralSecurityException) {
            throw HandshakeException("Invalid key from receiver")
        }
        try {
            plainOut.writeByte(Protocol.STATUS_OK)
            plainOut.write(serverPublic)
            plainOut.flush()
        } catch (e: IOException) {
            throw HandshakeException("Handshake failed: ${e.message}")
        }

        val secureIn = SecureInputStream(rawIn, keys.clientToServer)
        val input = DataInputStream(secureIn)
        val output = DataOutputStream(SecureOutputStream(rawOut, keys.serverToClient))
        try {
            if (input.readInt() != Protocol.MAGIC) throw HandshakeException("Wrong code")
            output.writeInt(Protocol.MAGIC)
            output.flush()
        } catch (e: HandshakeException) {
            throw e
        } catch (e: IOException) {
            throw HandshakeException("Wrong code or tampering: ${e.message}")
        }
        return SecureStreams(input, output, { secureIn.hasPending() }, { secureIn.peek() })
    }
}
