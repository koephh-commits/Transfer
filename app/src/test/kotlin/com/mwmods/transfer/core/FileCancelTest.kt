// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.core

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * The user can drop ONE file of a moving batch, from either phone, without stopping the others.
 * These run real transfers over a loopback socket and look at what arrived, what was said on each side and how
 * much really travelled.
 */
class FileCancelTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val toClose = ArrayList<AutoCloseable>()

    @After
    fun cleanUp() {
        toClose.forEach { runCatching { it.close() } }
    }

    private class Rec(
        private val planHook: () -> Unit = {},
        private val progressHook: (Int, Int, Long) -> Unit = { _, _, _ -> },
        private val doneHook: (Int, Int) -> Unit = { _, _ -> }
    ) : TransferListener {
        val events = CopyOnWriteArrayList<String>()
        @Volatile var lastDone = -1L
        @Volatile var lastTotal = -1L

        override fun onPlan(groups: List<GroupOffer>) {
            events.add("plan")
            planHook()
        }

        override fun onFileDone(groupId: Int, fileIndex: Int) {
            events.add("done:$groupId/$fileIndex")
            doneHook(groupId, fileIndex)
        }

        override fun onFileCancelled(groupId: Int, fileIndex: Int) {
            events.add("cancelled:$groupId/$fileIndex")
        }

        override fun onProgress(groupId: Int, fileIndex: Int, doneBytes: Long, totalBytes: Long) {
            lastDone = doneBytes
            lastTotal = totalBytes
            progressHook(groupId, fileIndex, doneBytes)
        }

        fun count(event: String) = events.count { it == event }
    }

    private class Run(
        val result: TransferResult,
        val sender: Rec,
        val receiver: Rec,
        val senderResult: TransferResult?,
        val senderError: Throwable?,
        val bytesOnWire: Long
    )

    private fun randomFile(dir: File, rel: String, size: Int): File {
        val f = File(dir, rel)
        f.parentFile?.mkdirs()
        val bytes = ByteArray(size)
        Random(size.toLong() + rel.hashCode()).nextBytes(bytes)
        f.writeBytes(bytes)
        return f
    }

    /** Hands its bytes out slowly (about 30 MB/s), so a cancel made while it is moving really lands in the middle of a big file. */
    private class SlowSource(private val inner: JavaFileSource) : FileSource {
        override val relPath: String get() = inner.relPath
        override val size: Long get() = inner.size
        override fun open(): java.io.InputStream = object : java.io.InputStream() {
            private val stream = inner.open()
            override fun read(): Int = stream.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                Thread.sleep(2)
                return stream.read(b, off, len)
            }
            override fun close() = stream.close()
        }
    }

    private fun filesGroup(src: File, id: Int = 1) =
        SendGroup(id, GroupKind.FILE, "Files", emptyMap(), JavaFileSource.fromDirectory(src))

    private fun slowFilesGroup(src: File, id: Int = 1) =
        SendGroup(id, GroupKind.FILE, "Files", emptyMap(), JavaFileSource.fromDirectory(src).map { SlowSource(it) })

    /** What really arrived under [out]: relative path -> bytes (leftovers like ".part" files show up too). */
    private fun arrived(out: File): Map<String, ByteArray> =
        out.walkTopDown().filter { it.isFile }.associate { it.relativeTo(out).invariantSeparatorsPath to it.readBytes() }

    private class Resolver(val root: File, val ledgerInUse: ResumeLedger) : DestinationResolver {
        override fun sinkFor(group: GroupOffer): FileSink = JavaFileSink(root, resumable = true)
        override fun ledger(): ResumeLedger = ledgerInUse
    }

    /**
     * One batch from a sender to a receiver. The hooks get each side's canceller, so a test can cancel from inside a
     * callback (a plan, some progress, a finished file) the way the screen would a moment after the user's tap.
     */
    private fun transfer(
        groups: List<SendGroup>,
        out: File,
        chooser: (List<GroupOffer>) -> Collection<Int> = { offers -> offers.map { it.id } },
        ledger: ResumeLedger = MemoryLedger(),
        onSenderPlan: (FileCanceller) -> Unit = {},
        onSenderProgress: (FileCanceller, Int, Int, Long) -> Unit = { _, _, _, _ -> },
        onReceiverPlan: (FileCanceller) -> Unit = {},
        onReceiverProgress: (FileCanceller, Int, Int, Long) -> Unit = { _, _, _, _ -> },
        onReceiverDone: (FileCanceller, Int, Int) -> Unit = { _, _, _ -> }
    ): Run {
        lateinit var sender: FileTransferSender
        lateinit var receiver: FileTransferReceiver
        val senderRec = Rec(
            planHook = { onSenderPlan(sender) },
            progressHook = { g, f, d -> onSenderProgress(sender, g, f, d) }
        )
        val receiverRec = Rec(
            planHook = { onReceiverPlan(receiver) },
            progressHook = { g, f, d -> onReceiverProgress(receiver, g, f, d) },
            doneHook = { g, f -> onReceiverDone(receiver, g, f) }
        )
        val token = Protocol.newToken()
        sender = FileTransferSender(token, groups, senderRec, stallTimeoutMs = 5_000)
        val port = sender.start()
        var senderResult: TransferResult? = null
        var senderError: Throwable? = null
        val senderThread = thread(isDaemon = true) {
            try {
                senderResult = sender.serveOnce(10_000)
            } catch (e: Throwable) {
                senderError = e
            }
        }
        toClose.add(AutoCloseable { sender.cancel() })
        val proxy = FlakyProxy(port)
        toClose.add(proxy)
        receiver = FileTransferReceiver(
            SessionLink("127.0.0.1", proxy.port, token),
            Resolver(out, ledger),
            chooser,
            receiverRec
        )
        val result = receiver.receive()
        senderThread.join(15_000)
        return Run(result, senderRec, receiverRec, senderResult, senderError, proxy.bytesToClient)
    }

    private fun assertSameAs(src: File, rel: String, got: Map<String, ByteArray>) {
        val bytes = got[rel]
        assertNotNull("$rel did not arrive", bytes)
        assertArrayEquals("$rel arrived damaged", File(src, rel).readBytes(), bytes)
    }

    @Test
    fun theReceiverCancelsAFileThatHasNotStarted() {
        val src = tmp.newFolder("src")
        randomFile(src, "a.bin", 100_000)
        randomFile(src, "b.bin", 300_000)
        randomFile(src, "c.bin", 100_000)
        val out = tmp.newFolder("out")

        val run = transfer(listOf(filesGroup(src)), out, onReceiverPlan = { assertEquals(true, it.cancelFile(1, 1)) })

        assertTrue(run.result.ok)
        assertNull(run.senderError)
        assertEquals(setOf("a.bin", "c.bin"), arrived(out).keys)
        val got = arrived(out)
        assertSameAs(src, "a.bin", got)
        assertSameAs(src, "c.bin", got)
        // both phones heard about it exactly once, and it was not "done" anywhere
        assertEquals(1, run.receiver.count("cancelled:1/1"))
        assertEquals(1, run.sender.count("cancelled:1/1"))
        assertEquals(listOf("done:1/0", "done:1/2"), run.receiver.events.filter { it.startsWith("done") })
        assertEquals(listOf("done:1/0", "done:1/2"), run.sender.events.filter { it.startsWith("done") })
        // the bar passes the cancelled file and ends full
        assertEquals(500_000L, run.receiver.lastTotal)
        assertEquals(500_000L, run.receiver.lastDone)
        assertEquals(500_000L, run.sender.lastDone)
        // and the bytes of the cancelled file never travelled
        assertTrue("only about ${200_000} bytes of data were needed, ${run.bytesOnWire} travelled", run.bytesOnWire < 300_000)
    }

    @Test
    fun theSenderCancelsAFileThatHasNotStarted() {
        val src = tmp.newFolder("src")
        randomFile(src, "a.bin", 100_000)
        randomFile(src, "b.bin", 300_000)
        randomFile(src, "c.bin", 100_000)
        val out = tmp.newFolder("out")

        val run = transfer(listOf(filesGroup(src)), out, onSenderPlan = { assertEquals(true, it.cancelFile(1, 1)) })

        assertTrue(run.result.ok)
        assertNull(run.senderError)
        val got = arrived(out)
        assertEquals(setOf("a.bin", "c.bin"), got.keys)
        assertSameAs(src, "a.bin", got)
        assertSameAs(src, "c.bin", got)
        assertEquals(1, run.receiver.count("cancelled:1/1"))
        assertEquals(1, run.sender.count("cancelled:1/1"))
        // the receiver learns about it before a.bin ends: its screen does not wait for the file's turn
        assertTrue(run.receiver.events.indexOf("cancelled:1/1") < run.receiver.events.indexOf("done:1/0"))
        assertEquals(500_000L, run.receiver.lastDone)
        assertEquals(500_000L, run.sender.lastDone)
        assertTrue(run.bytesOnWire < 300_000)
    }

    @Test
    fun theReceiverCancelsTheFileThatIsMoving() {
        val src = tmp.newFolder("src")
        randomFile(src, "a.bin", 10_000)
        randomFile(src, "b.bin", 20_000_000)
        randomFile(src, "c.bin", 50_000)
        val out = tmp.newFolder("out")
        var asked = false

        val run = transfer(
            listOf(slowFilesGroup(src)), out,
            onReceiverProgress = { r, g, f, done ->
                if (f == 1 && done > 10_000 + 600_000 && !asked) {
                    asked = true
                    assertEquals(true, r.cancelFile(g, f))
                }
            }
        )

        assertTrue(asked)
        assertTrue(run.result.ok)
        val got = arrived(out)
        assertEquals("nothing of b.bin is left, not even a half-written part", setOf("a.bin", "c.bin"), got.keys)
        assertSameAs(src, "a.bin", got)
        assertSameAs(src, "c.bin", got)
        assertEquals(1, run.receiver.count("cancelled:1/1"))
        assertEquals(1, run.sender.count("cancelled:1/1"))
        assertEquals(0, run.receiver.count("done:1/1"))
        assertEquals(0, run.sender.count("done:1/1"))
        assertEquals(1, run.receiver.count("done:1/2"))
        assertEquals(20_060_000L, run.receiver.lastDone)
        assertEquals(20_060_000L, run.sender.lastDone)
        assertTrue("the sender stopped sending b.bin (${run.bytesOnWire} bytes travelled)", run.bytesOnWire < 12_000_000)
    }

    @Test
    fun theSenderCancelsTheFileThatIsMoving() {
        val src = tmp.newFolder("src")
        randomFile(src, "a.bin", 10_000)
        randomFile(src, "b.bin", 20_000_000)
        randomFile(src, "c.bin", 50_000)
        val out = tmp.newFolder("out")
        var asked = false

        val run = transfer(
            listOf(slowFilesGroup(src)), out,
            onSenderProgress = { s, g, f, done ->
                if (f == 1 && done > 10_000 + 600_000 && !asked) {
                    asked = true
                    assertEquals(true, s.cancelFile(g, f))
                }
            }
        )

        assertTrue(asked)
        assertTrue(run.result.ok)
        assertNull(run.senderError)
        val got = arrived(out)
        assertEquals(setOf("a.bin", "c.bin"), got.keys)
        assertSameAs(src, "a.bin", got)
        assertSameAs(src, "c.bin", got)
        assertEquals(1, run.receiver.count("cancelled:1/1"))
        assertEquals(1, run.sender.count("cancelled:1/1"))
        assertEquals(0, run.receiver.count("done:1/1"))
        assertEquals(20_060_000L, run.receiver.lastDone)
        assertEquals(20_060_000L, run.sender.lastDone)
        assertTrue("the sender stopped sending b.bin (${run.bytesOnWire} bytes travelled)", run.bytesOnWire < 12_000_000)
    }

    @Test
    fun eachFileIsCancelledOnItsOwnFromEitherPhone() {
        val src = tmp.newFolder("src")
        for (i in 0 until 6) randomFile(src, "f$i.bin", 40_000 + i)
        val out = tmp.newFolder("out")

        val run = transfer(
            listOf(filesGroup(src)), out,
            onReceiverPlan = { assertEquals(true, it.cancelFile(1, 1)) },
            onSenderPlan = { assertEquals(true, it.cancelFile(1, 3)) }
        )

        assertTrue(run.result.ok)
        val got = arrived(out)
        assertEquals(setOf("f0.bin", "f2.bin", "f4.bin", "f5.bin"), got.keys)
        for (name in got.keys) assertSameAs(src, name, got)
        for (side in listOf(run.sender, run.receiver)) {
            assertEquals(1, side.count("cancelled:1/1"))
            assertEquals(1, side.count("cancelled:1/3"))
            assertEquals(4, side.events.count { it.startsWith("done") })
            assertEquals(src.listFiles()!!.sumOf { it.length() }, side.lastDone)
        }
    }

    @Test
    fun bothPhonesCancellingTheSameFileIsFine() {
        val src = tmp.newFolder("src")
        randomFile(src, "a.bin", 30_000)
        randomFile(src, "b.bin", 30_000)
        val out = tmp.newFolder("out")

        val run = transfer(
            listOf(filesGroup(src)), out,
            onReceiverPlan = { assertEquals(true, it.cancelFile(1, 0)) },
            onSenderPlan = { assertEquals(true, it.cancelFile(1, 0)) }
        )

        assertTrue(run.result.ok)
        assertEquals(setOf("b.bin"), arrived(out).keys)
        assertEquals(1, run.receiver.count("cancelled:1/0"))
        assertEquals(1, run.sender.count("cancelled:1/0"))
    }

    @Test
    fun aFileThatEndedCannotBeCancelled() {
        val src = tmp.newFolder("src")
        randomFile(src, "a.bin", 30_000)
        randomFile(src, "b.bin", 30_000)
        val out = tmp.newFolder("out")
        lateinit var late: FileCanceller

        val run = transfer(
            listOf(filesGroup(src)), out,
            onReceiverPlan = {
                late = it
                assertEquals("a file that is not in this batch", false, it.cancelFile(1, 7))
                assertEquals("a group that is not in this batch", false, it.cancelFile(9, 0))
            },
            onReceiverDone = { r, g, f ->
                if (f == 0) assertEquals("a.bin is done and kept: it cannot be cancelled now", false, r.cancelFile(g, f))
            }
        )

        assertTrue(run.result.ok)
        assertEquals(setOf("a.bin", "b.bin"), arrived(out).keys)
        assertEquals(0, run.receiver.events.count { it.startsWith("cancelled") })
        // once the batch is over nothing can be cancelled
        assertEquals(false, late.cancelFile(1, 1))
    }

    @Test
    fun cancellingBeforeAnythingMovesIsRefused() {
        val src = tmp.newFolder("src")
        randomFile(src, "a.bin", 100)
        val sender = FileTransferSender(Protocol.newToken(), listOf(filesGroup(src)))
        assertNull(sender.cancelFile(1, 0))
        val receiver = FileTransferReceiver(SessionLink("127.0.0.1", 1, Protocol.newToken()), Resolver(tmp.newFolder("o"), MemoryLedger()))
        assertNull(receiver.cancelFile(1, 0))
    }

    @Test
    fun aCancelledGameLeavesTheOtherGroupsAlone() {
        val src = tmp.newFolder("src")
        randomFile(src, "photo.jpg", 60_000)
        val obbSrc = tmp.newFolder("obbsrc")
        randomFile(obbSrc, "main.5.com.example.game.obb", 500_000)
        randomFile(obbSrc, "patch.5.com.example.game.obb", 70_000)
        val groups = listOf(
            filesGroup(src, 1),
            SendGroup(2, GroupKind.OBB, "Game", mapOf(Meta.PACKAGE to "com.example.game"), JavaFileSource.fromDirectory(obbSrc))
        )
        val out = tmp.newFolder("out")

        // the screen cancels a whole group by cancelling each of its files
        val run = transfer(groups, out, onReceiverPlan = {
            assertEquals(true, it.cancelFile(2, 0))
            assertEquals(true, it.cancelFile(2, 1))
        })

        assertTrue(run.result.ok)
        assertEquals(setOf("photo.jpg"), arrived(out).keys)
        assertEquals(1, run.sender.count("cancelled:2/0"))
        assertEquals(1, run.sender.count("cancelled:2/1"))
        assertEquals(630_000L, run.sender.lastDone)
        assertEquals(630_000L, run.receiver.lastDone)
    }

    @Test
    fun aHalfWrittenFileThatIsCancelledOnTheNextTryIsThrownAway() {
        val src = tmp.newFolder("src")
        randomFile(src, "a.bin", 200_000)
        randomFile(src, "b.bin", 2_000_000)
        randomFile(src, "c.bin", 100_000)
        val out = tmp.newFolder("out")
        val ledger = MemoryLedger()

        // first try: the connection is cut in the middle of b.bin, which leaves a half-written part
        val token = Protocol.newToken()
        val first = FileTransferSender(token, listOf(filesGroup(src)), stallTimeoutMs = 3_000)
        val firstPort = first.start()
        thread(isDaemon = true) { runCatching { first.serveOnce(10_000) } }
        val proxy = FlakyProxy(firstPort)
        toClose.add(proxy)
        proxy.cutAfter(900_000)
        try {
            FileTransferReceiver(SessionLink("127.0.0.1", proxy.port, token), Resolver(out, ledger)).receive()
            throw AssertionError("the first try must break")
        } catch (e: java.io.IOException) {
            first.cancel()
        }
        assertTrue("a half-written part was left", arrived(out).keys.any { it.contains(".part") })

        // second try: the user drops b.bin while the batch is reconnecting (the screen applies it once the plan is back)
        val run = transfer(listOf(filesGroup(src)), out, ledger = ledger, onReceiverPlan = { assertEquals(true, it.cancelFile(1, 1)) })

        assertTrue(run.result.ok)
        val got = arrived(out)
        assertEquals("no b.bin and no leftover part", setOf("a.bin", "c.bin"), got.keys)
        assertSameAs(src, "a.bin", got)
        assertSameAs(src, "c.bin", got)
        assertEquals(1, run.sender.count("cancelled:1/1"))
    }

    @Test
    fun aCancelFromTheSenderIsAlsoRememberedWhenItRunsAgain() {
        // a retry is a new round: the screen applies the cancel again as soon as the plan comes back, so the file stays out
        val src = tmp.newFolder("src")
        randomFile(src, "a.bin", 50_000)
        randomFile(src, "b.bin", 50_000)
        val out = tmp.newFolder("out")
        val ledger = MemoryLedger()

        val run1 = transfer(listOf(filesGroup(src)), out, ledger = ledger, onSenderPlan = { assertEquals(true, it.cancelFile(1, 1)) })
        assertTrue(run1.result.ok)
        assertEquals(setOf("a.bin"), arrived(out).keys)

        val out2 = tmp.newFolder("out2")
        val run2 = transfer(listOf(filesGroup(src)), out2, onSenderPlan = { assertEquals(true, it.cancelFile(1, 1)) })
        assertTrue(run2.result.ok)
        assertEquals(setOf("a.bin"), arrived(out2).keys)
        assertEquals(1, run2.receiver.count("cancelled:1/1"))
    }

    @Test
    fun aMalformedNoticeAboutAFileThatIsNotThereIsIgnored() {
        // a notice for a file that is not in the batch must not break anything
        val src = tmp.newFolder("src")
        randomFile(src, "a.bin", 20_000)
        val token = Protocol.newToken()
        val sender = FileTransferSender(token, listOf(filesGroup(src)), stallTimeoutMs = 3_000)
        val port = sender.start()
        toClose.add(AutoCloseable { sender.cancel() })
        val done = thread(isDaemon = true) { runCatching { sender.serveOnce(10_000) } }
        val sock = java.net.Socket("127.0.0.1", port)
        toClose.add(sock)
        val rawIn = java.io.BufferedInputStream(sock.getInputStream(), Protocol.BUFFER_SIZE)
        val channel = Handshake.asClient(rawIn, sock.getOutputStream(), token)
        channel.input.readOffer()
        channel.output.writeAccept(setOf(1))
        channel.output.writeResume(emptyList())
        channel.output.writeCancelMessage(77, 5)   // not in this batch
        channel.output.flush()
        assertEquals(0L, channel.input.readLong())
        var total = 0
        while (true) {
            val n = channel.input.readInt()
            if (n == Protocol.CHUNK_END) break
            assertTrue(n > 0)
            channel.input.readFully(ByteArray(n))
            total += n
        }
        assertEquals(20_000, total)
        channel.input.readInt()   // CRC
        assertEquals(Protocol.END_MARKER, channel.input.readInt())
        channel.output.writeByte(Protocol.MSG_FAILURES)
        channel.output.writeFailures(emptyList())
        done.join(10_000)
    }

    // ------------------------------------------------------------ inside a two-way session

    private class SessionRec(private val onPlan: (Boolean) -> Unit = {}) : SessionListener {
        val cancelled = CopyOnWriteArrayList<String>()
        val finished = java.util.concurrent.LinkedBlockingQueue<TransferResult>()
        val failures = CopyOnWriteArrayList<Throwable>()

        override fun onRoundPlan(sending: Boolean, groups: List<GroupOffer>) = onPlan(sending)

        override fun onFileCancelled(sending: Boolean, groupId: Int, fileIndex: Int) {
            cancelled.add("${if (sending) "send" else "recv"}:$groupId/$fileIndex")
        }

        override fun onRoundFinished(sending: Boolean, result: TransferResult, offers: List<GroupOffer>) {
            finished.add(result)
        }

        override fun onRoundFailed(sending: Boolean, error: Throwable) {
            failures.add(error)
        }
    }

    @Test
    fun theGuestCancelsAFileOfWhatTheHostSends() {
        val src = tmp.newFolder("hostSrc")
        randomFile(src, "a.bin", 60_000)
        randomFile(src, "b.bin", 90_000)
        randomFile(src, "c.bin", 60_000)
        val guestOut = tmp.newFolder("guestOut")
        val token = Protocol.newToken()
        lateinit var guest: SessionGuest
        val hostRec = SessionRec()
        val guestRec = SessionRec { sending -> if (!sending) assertEquals(true, guest.cancelFile(1, 1)) }
        val host = SessionHost(token, listOf(filesGroup(src)), { JavaFileSink(tmp.newFolder("hostOut")) }, { o -> o.map { it.id } }, hostRec)
        toClose.add(AutoCloseable { host.cancel() })
        val port = host.start()
        thread(isDaemon = true) { runCatching { host.run(10_000) } }
        guest = SessionGuest(SessionLink("127.0.0.1", port, token), { JavaFileSink(guestOut) }, { o -> o.map { it.id } }, guestRec)
        toClose.add(AutoCloseable { guest.cancel() })
        thread(isDaemon = true) { runCatching { guest.run() } }

        val result = guestRec.finished.poll(15, java.util.concurrent.TimeUnit.SECONDS)
        assertNotNull("the batch did not finish; failures=${guestRec.failures}", result)
        assertTrue(result!!.ok)
        assertEquals(setOf("a.bin", "c.bin"), arrived(guestOut).keys)
        assertEquals(listOf("recv:1/1"), guestRec.cancelled.toList())
        // the host's phone hears it too, as a batch it SENDS
        assertNotNull(hostRec.finished.poll(15, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(listOf("send:1/1"), hostRec.cancelled.toList())
        // nothing is moving any more (the round lets go of its hook a moment after it reports)
        val until = System.nanoTime() + 5_000_000_000L
        while ((host.cancelFile(1, 0) != null || guest.cancelFile(1, 0) != null) && System.nanoTime() < until) Thread.sleep(20)
        assertNull(host.cancelFile(1, 0))
        assertNull(guest.cancelFile(1, 0))
    }

    @Test
    fun theHostCancelsAFileOfWhatTheGuestSends() {
        val src = tmp.newFolder("guestSrc")
        randomFile(src, "a.bin", 60_000)
        randomFile(src, "b.bin", 90_000)
        val hostOut = tmp.newFolder("hostOut")
        val token = Protocol.newToken()
        lateinit var host: SessionHost
        val hostRec = SessionRec { sending -> if (!sending) assertEquals(true, host.cancelFile(1, 0)) }
        val guestRec = SessionRec()
        host = SessionHost(token, emptyList(), { JavaFileSink(hostOut) }, { o -> o.map { it.id } }, hostRec)
        toClose.add(AutoCloseable { host.cancel() })
        val port = host.start()
        thread(isDaemon = true) { runCatching { host.run(10_000) } }
        val guest = SessionGuest(SessionLink("127.0.0.1", port, token), { JavaFileSink(tmp.newFolder("guestOut")) }, { o -> o.map { it.id } }, guestRec)
        toClose.add(AutoCloseable { guest.cancel() })
        thread(isDaemon = true) { runCatching { guest.run() } }
        guest.send(listOf(filesGroup(src)))

        val result = hostRec.finished.poll(15, java.util.concurrent.TimeUnit.SECONDS)
        assertNotNull("the batch did not finish; failures=${hostRec.failures}", result)
        assertTrue(result!!.ok)
        assertEquals(setOf("b.bin"), arrived(hostOut).keys)
        assertEquals(listOf("recv:1/0"), hostRec.cancelled.toList())
        assertNotNull(guestRec.finished.poll(15, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(listOf("send:1/0"), guestRec.cancelled.toList())
    }
}
