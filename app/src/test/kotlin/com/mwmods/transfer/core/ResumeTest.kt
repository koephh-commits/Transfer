// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.core

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.Random
import kotlin.concurrent.thread

/** A transfer that breaks in the middle and is tried again: what arrived is kept and only the rest travels. */
class ResumeTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val toClose = ArrayList<AutoCloseable>()

    @After
    fun cleanUp() {
        toClose.forEach { runCatching { it.close() } }
    }

    private class Resolver(val root: File, val ledgerInUse: ResumeLedger) : DestinationResolver {
        override fun sinkFor(group: GroupOffer): FileSink = JavaFileSink(root, resumable = true)
        override fun ledger(): ResumeLedger = ledgerInUse
    }

    private fun randomFile(dir: File, rel: String, size: Int, seed: Long = size.toLong()): File {
        val f = File(dir, rel)
        f.parentFile?.mkdirs()
        val bytes = ByteArray(size)
        Random(seed).nextBytes(bytes)
        f.writeBytes(bytes)
        return f
    }

    private fun groupOf(dir: File) = listOf(SendGroup(1, GroupKind.FILE, "Files", emptyMap(), JavaFileSource.fromDirectory(dir)))

    private class Attempt(val sender: FileTransferSender, val port: Int, val token: String) {
        @Volatile var error: Throwable? = null
        @Volatile var result: TransferResult? = null
        val thread: Thread = thread(isDaemon = true) {
            try {
                result = sender.serveOnce(10_000)
            } catch (e: Throwable) {
                error = e
            }
        }
    }

    private fun startSender(src: File): Attempt {
        val token = Protocol.newToken()
        val sender = FileTransferSender(token, groupOf(src), stallTimeoutMs = 3_000)
        return Attempt(sender, sender.start(), token)
    }

    /** One attempt through a proxy that may cut it. Returns the receiver's result, or the exception it died with. */
    private fun attempt(src: File, resolver: Resolver, cutAfter: Long?): Pair<TransferResult?, Throwable?> {
        val sender = startSender(src)
        val proxy = FlakyProxy(sender.port)
        toClose.add(proxy)
        if (cutAfter != null) proxy.cutAfter(cutAfter)
        return try {
            val result = FileTransferReceiver(SessionLink("127.0.0.1", proxy.port, sender.token), resolver).receive()
            sender.thread.join(10_000)
            attemptBytes = proxy.bytesToClient
            Pair(result, null)
        } catch (e: Throwable) {
            attemptBytes = proxy.bytesToClient
            sender.sender.cancel()
            Pair(null, e)
        }
    }

    private var attemptBytes = 0L

    private fun partFiles(dir: File): List<File> =
        dir.walkTopDown().filter { it.isFile && JavaFileSink.isPartName(it.name) }.toList()

    private fun finals(dir: File): List<String> =
        dir.walkTopDown().filter { it.isFile && !JavaFileSink.isPartName(it.name) }.map { it.name }.sorted().toList()

    @Test
    fun aBrokenFile_continuesFromWhereItStopped() {
        val src = tmp.newFolder("src")
        val big = randomFile(src, "big.bin", 3 * 1024 * 1024)
        val out = tmp.newFolder("out")
        val resolver = Resolver(out, MemoryLedger())

        val (r1, e1) = attempt(src, resolver, cutAfter = 1_200_000)
        assertTrue("the first attempt must break", r1 == null && e1 is IOException)
        assertFalse("a half file must not carry the real name", File(out, "big.bin").exists())
        val part = partFiles(out).single()
        assertTrue("what arrived is kept (${part.length()})", part.length() in 500_000L..2_400_000L)
        val kept = part.length()

        val (r2, e2) = attempt(src, resolver, cutAfter = null)
        assertEquals(e2.toString(), null, e2)
        assertTrue(r2!!.ok)
        assertArrayEquals(big.readBytes(), File(out, "big.bin").readBytes())
        assertTrue("no temporary file is left", partFiles(out).isEmpty())
        // the second attempt sent about what was missing, not the whole file again
        assertTrue("sent $attemptBytes for ${big.length() - kept} missing", attemptBytes < big.length() - kept + 200_000)
    }

    @Test
    fun completeFiles_areSkipped_notDuplicated() {
        val src = tmp.newFolder("src")
        val a = randomFile(src, "a.bin", 200_000)
        val empty = randomFile(src, "b-empty.bin", 0)
        val big = randomFile(src, "c.bin", 2_000_000)
        val d = randomFile(src, "d.bin", 300_000)
        val out = tmp.newFolder("out")
        val resolver = Resolver(out, MemoryLedger())

        val (r1, _) = attempt(src, resolver, cutAfter = 900_000)
        assertTrue(r1 == null)
        assertEquals(listOf("a.bin", "b-empty.bin"), finals(out))

        val (r2, e2) = attempt(src, resolver, cutAfter = null)
        assertEquals(e2.toString(), null, e2)
        assertTrue(r2!!.ok)
        // same names as before: nothing was received twice ("a (1).bin")
        assertEquals(listOf("a.bin", "b-empty.bin", "c.bin", "d.bin"), finals(out))
        assertArrayEquals(a.readBytes(), File(out, "a.bin").readBytes())
        assertEquals(0L, File(out, "b-empty.bin").length())
        assertArrayEquals(big.readBytes(), File(out, "c.bin").readBytes())
        assertArrayEquals(d.readBytes(), File(out, "d.bin").readBytes())
        // a.bin did not travel again
        assertTrue("sent $attemptBytes", attemptBytes < 2_000_000 + 300_000 - 400_000 + 300_000)
    }

    @Test
    fun aFileThatChanged_isSentAgainFromTheStart() {
        val src = tmp.newFolder("src")
        randomFile(src, "big.bin", 2_000_000, seed = 1)
        val out = tmp.newFolder("out")
        val resolver = Resolver(out, MemoryLedger())

        val (r1, _) = attempt(src, resolver, cutAfter = 800_000)
        assertTrue(r1 == null)
        assertTrue(partFiles(out).single().length() > 0)

        // same name and size, other content: the first bytes no longer match what the receiver kept
        val changed = randomFile(src, "big.bin", 2_000_000, seed = 2)
        val (r2, e2) = attempt(src, resolver, cutAfter = null)
        assertEquals(e2.toString(), null, e2)
        assertTrue(r2!!.ok)
        assertArrayEquals(changed.readBytes(), File(out, "big.bin").readBytes())
        assertTrue("it went again from the start: $attemptBytes", attemptBytes >= 2_000_000)
    }

    @Test
    fun aDamagedHalfFile_isSentAgainFromTheStart() {
        val src = tmp.newFolder("src")
        val big = randomFile(src, "big.bin", 2_000_000)
        val out = tmp.newFolder("out")
        val resolver = Resolver(out, MemoryLedger())

        attempt(src, resolver, cutAfter = 800_000)
        val part = partFiles(out).single()
        val bytes = part.readBytes()
        bytes[bytes.size / 2] = (bytes[bytes.size / 2] + 1).toByte()   // the storage lost a bit
        part.writeBytes(bytes)

        val (r2, e2) = attempt(src, resolver, cutAfter = null)
        assertEquals(e2.toString(), null, e2)
        assertTrue(r2!!.ok)
        assertArrayEquals(big.readBytes(), File(out, "big.bin").readBytes())
    }

    @Test
    fun aFinishedBatch_leavesNothingToSkip_soTheSameFilesArriveAgain() {
        val src = tmp.newFolder("src")
        randomFile(src, "one.bin", 50_000)
        val out = tmp.newFolder("out")
        val ledger = MemoryLedger()
        val resolver = Resolver(out, ledger)

        assertTrue(attempt(src, resolver, null).first!!.ok)
        assertEquals("the ledger is cleared when the batch ends well", 0, ledger.size)

        // sending the same file on purpose a second time keeps working like before: a second copy
        assertTrue(attempt(src, resolver, null).first!!.ok)
        assertEquals(listOf("one (1).bin", "one.bin"), finals(out))
    }

    @Test
    fun aDeletedFile_isNotClaimedAsReceived() {
        val src = tmp.newFolder("src")
        randomFile(src, "a.bin", 100_000)
        randomFile(src, "b.bin", 2_000_000)
        val out = tmp.newFolder("out")
        val resolver = Resolver(out, MemoryLedger())

        attempt(src, resolver, cutAfter = 700_000)
        assertTrue(File(out, "a.bin").delete())   // the user removed it before trying again

        val (r2, e2) = attempt(src, resolver, cutAfter = null)
        assertEquals(e2.toString(), null, e2)
        assertTrue(r2!!.ok)
        assertEquals(listOf("a.bin", "b.bin"), finals(out))
    }

    @Test
    fun aSenderStuckOnADeadConnection_dropsItByItself() {
        val src = tmp.newFolder("src")
        randomFile(src, "big.bin", 40_000_000)
        val token = Protocol.newToken()
        val sender = FileTransferSender(token, groupOf(src), stallTimeoutMs = 1_000)
        val port = sender.start()
        val done = java.util.concurrent.CountDownLatch(1)
        var error: Throwable? = null
        thread(isDaemon = true) {
            try {
                sender.serveOnce(10_000)
            } catch (e: Throwable) {
                error = e
            }
            done.countDown()
        }
        toClose.add(AutoCloseable { sender.cancel() })

        // a receiver that connects and then never reads: the sender's writes block once the buffers are full
        val sock = java.net.Socket("127.0.0.1", port)
        toClose.add(sock)
        val link = SessionLink("127.0.0.1", port, token)
        val rawIn = java.io.BufferedInputStream(sock.getInputStream(), Protocol.BUFFER_SIZE)
        val channel = Handshake.asClient(rawIn, sock.getOutputStream(), link.token)
        channel.input.readOffer()
        channel.output.writeAccept(setOf(1))
        channel.output.writeResume(emptyList())
        assertTrue("the stalled sender never gave up", done.await(20, java.util.concurrent.TimeUnit.SECONDS))
        assertNotNull(error)
    }

    @Test
    fun aMalformedResumePoint_isRefused() {
        // a receiver claiming more bytes than the file has: the sender just sends the file from the start
        val src = tmp.newFolder("src")
        val f = randomFile(src, "x.bin", 10_000)
        val sender = startSender(src)
        val sock = java.net.Socket("127.0.0.1", sender.port)
        toClose.add(sock)
        val rawIn = java.io.BufferedInputStream(sock.getInputStream(), Protocol.BUFFER_SIZE)
        val channel = Handshake.asClient(rawIn, sock.getOutputStream(), sender.token)
        channel.input.readOffer()
        channel.output.writeAccept(setOf(1))
        channel.output.writeResume(listOf(ResumeEntry(1, 0, 999_999, 123)))
        assertEquals(0L, channel.input.readLong())
        val data = java.io.ByteArrayOutputStream()
        while (true) {
            val n = channel.input.readInt()   // chunks: a length, then that many bytes; 0 ends the file
            if (n == Protocol.CHUNK_END) break
            val chunk = ByteArray(n)
            channel.input.readFully(chunk)
            data.write(chunk)
        }
        assertArrayEquals(f.readBytes(), data.toByteArray())
        channel.input.readInt()   // CRC
        assertEquals(Protocol.END_MARKER, channel.input.readInt())
        channel.output.writeByte(Protocol.MSG_FAILURES)
        channel.output.writeFailures(emptyList())
        sender.thread.join(10_000)
        if (sender.error != null) fail(sender.error.toString())
    }

    @Test
    fun anOlderAppVersion_isToldToUpdate() {
        val src = tmp.newFolder("src")
        randomFile(src, "x.bin", 1_000)
        val sender = startSender(src)
        // a phone that still speaks the previous protocol version
        val sock = java.net.Socket("127.0.0.1", sender.port)
        toClose.add(sock)
        val out = java.io.DataOutputStream(sock.getOutputStream())
        out.writeInt(Protocol.MAGIC)
        out.writeByte(Protocol.VERSION - 1)
        out.write(ByteArray(64))
        out.flush()
        assertEquals(Protocol.STATUS_BAD_VERSION, sock.getInputStream().read())
    }
}
