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
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The user can pause ONE line of a moving batch from either phone and resume it from either phone. Files travel one
 * after the other, so a paused file holds the batch at that point (the connection stays open) and the rest goes on
 * from the same byte when it is resumed. These run real transfers over a loopback socket.
 */
class FilePauseTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val toClose = ArrayList<AutoCloseable>()

    @After
    fun cleanUp() {
        toClose.forEach { runCatching { it.close() } }
    }

    private class Rec : TransferListener {
        val events = CopyOnWriteArrayList<String>()
        @Volatile var lastDone = -1L
        @Volatile var lastTotal = -1L
        @Volatile var plan = false

        override fun onPlan(groups: List<GroupOffer>) {
            plan = true
            events.add("plan")
        }

        override fun onFileDone(groupId: Int, fileIndex: Int) {
            events.add("done:$groupId/$fileIndex")
        }

        override fun onFileCancelled(groupId: Int, fileIndex: Int) {
            events.add("cancelled:$groupId/$fileIndex")
        }

        override fun onFilePaused(groupId: Int, fileIndex: Int, paused: Boolean) {
            events.add((if (paused) "paused:" else "resumed:") + "$groupId/$fileIndex")
        }

        override fun onProgress(groupId: Int, fileIndex: Int, doneBytes: Long, totalBytes: Long) {
            lastDone = doneBytes
            lastTotal = totalBytes
        }

        fun count(event: String) = events.count { it == event }
    }

    /** The two ends of one batch, and what the script saw while it ran. */
    private class Ends(val sender: FileTransferSender, val receiver: FileTransferReceiver, val sRec: Rec, val rRec: Rec)

    private class Run(val result: TransferResult, val ends: Ends, val senderError: Throwable?, val scriptError: Throwable?)

    private fun randomFile(dir: File, rel: String, size: Int): File {
        val f = File(dir, rel)
        f.parentFile?.mkdirs()
        val bytes = ByteArray(size)
        Random(size.toLong() + rel.hashCode()).nextBytes(bytes)
        f.writeBytes(bytes)
        return f
    }

    /** Hands its bytes out slowly (about 30 MB/s), so a tap made while it is moving really lands in the middle of a big file. */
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

    private fun slowGroup(src: File, id: Int = 1) =
        SendGroup(id, GroupKind.FILE, "Files", emptyMap(), JavaFileSource.fromDirectory(src).map { SlowSource(it) })

    private fun arrived(out: File): Map<String, ByteArray> =
        out.walkTopDown().filter { it.isFile }.associate { it.relativeTo(out).invariantSeparatorsPath to it.readBytes() }

    private class Resolver(val root: File) : DestinationResolver {
        private val ledgerInUse = MemoryLedger()
        override fun sinkFor(group: GroupOffer): FileSink = JavaFileSink(root, resumable = true)
        override fun ledger(): ResumeLedger = ledgerInUse
    }

    /** Waits (polling) until [cond] holds; fails the test after [seconds]. */
    private fun waitFor(what: String, seconds: Long = 15, cond: () -> Boolean) {
        val until = System.nanoTime() + seconds * 1_000_000_000L
        while (!cond()) {
            if (System.nanoTime() > until) throw AssertionError("timed out waiting for: $what")
            Thread.sleep(10)
        }
    }

    /**
     * One batch from a sender to a receiver. [script] runs on its own thread as soon as both phones know the plan, so it
     * can tap ⏸ / ▶ on either phone, wait for things to happen, and look at what each side shows.
     */
    private fun transfer(
        groups: List<SendGroup>,
        out: File,
        stallMs: Long = 5_000,
        beatMs: Long = 200,
        script: (Ends) -> Unit
    ): Run {
        val sRec = Rec()
        val rRec = Rec()
        val token = Protocol.newToken()
        val sender = FileTransferSender(token, groups, sRec, stallTimeoutMs = stallMs, holdBeatMs = beatMs)
        val port = sender.start()
        toClose.add(AutoCloseable { sender.cancel() })
        var senderError: Throwable? = null
        val senderThread = thread(isDaemon = true) {
            try {
                sender.serveOnce(10_000)
            } catch (e: Throwable) {
                senderError = e
            }
        }
        val receiver = FileTransferReceiver(SessionLink("127.0.0.1", port, token), Resolver(out), { o -> o.map { it.id } }, rRec)
        val ends = Ends(sender, receiver, sRec, rRec)
        var scriptError: Throwable? = null
        val scriptThread = thread(isDaemon = true, name = "pause-script") {
            try {
                waitFor("both phones to know the plan") { sRec.plan && rRec.plan }
                script(ends)
            } catch (e: Throwable) {
                scriptError = e
                // do not leave the transfer waiting for a tap that will never come
                runCatching { ends.sender.pauseFile(1, 0, false); ends.sender.pauseFile(1, 1, false); ends.sender.pauseFile(1, 2, false) }
                runCatching { ends.receiver.pauseFile(1, 0, false); ends.receiver.pauseFile(1, 1, false); ends.receiver.pauseFile(1, 2, false) }
            }
        }
        val result = receiver.receive()
        senderThread.join(15_000)
        scriptThread.join(15_000)
        return Run(result, ends, senderError, scriptError)
    }

    /** What the script saw is checked here, after the run: a failed assertion inside a thread would otherwise be lost. */
    private fun assertClean(run: Run) {
        run.scriptError?.let { throw AssertionError("the script failed: $it", it) }
        assertNull("sender failed: ${run.senderError}", run.senderError)
        assertTrue(run.result.ok)
    }

    private fun assertAllArrived(src: File, out: File) {
        val got = arrived(out)
        val names = src.walkTopDown().filter { it.isFile }.map { it.relativeTo(src).invariantSeparatorsPath }.toSet()
        assertEquals(names, got.keys)
        for (n in names) assertArrayEquals("$n arrived damaged", File(src, n).readBytes(), got[n])
    }

    /** Lets what is still on the wire arrive, then says whether the byte count of [rec] stood still for [ms]. */
    private fun standsStill(rec: Rec, ms: Long): Boolean {
        Thread.sleep(400)
        val before = rec.lastDone
        Thread.sleep(ms)
        return rec.lastDone == before
    }

    @Test
    fun theSenderPausesTheFileThatIsMovingAndResumesIt() {
        val src = tmp.newFolder("src")
        randomFile(src, "a.bin", 10_000)
        randomFile(src, "b.bin", 20_000_000)
        randomFile(src, "c.bin", 50_000)
        val out = tmp.newFolder("out")
        var still = false
        var heldAt = 0L

        val run = transfer(listOf(slowGroup(src)), out) { e ->
            waitFor("b.bin to be moving") { e.rRec.lastDone > 10_000 + 600_000 }
            assertEquals(true, e.sender.pauseFile(1, 1, true))
            still = standsStill(e.rRec, 1_200)
            heldAt = e.rRec.lastDone
            assertFalse("the file is not done while paused", e.rRec.events.contains("done:1/1"))
            assertEquals(true, e.sender.pauseFile(1, 1, false))
        }

        assertClean(run)
        assertTrue("nothing moved while the file was paused", still)
        assertTrue("it was held in the middle of b.bin", heldAt in (10_000 + 600_000)..(10_000 + 20_000_000 - 1))
        assertAllArrived(src, out)
        // both screens were told, once each way
        assertEquals(listOf("paused:1/1", "resumed:1/1"), run.ends.rRec.events.filter { it.startsWith("paused") || it.startsWith("resumed") })
        assertEquals(listOf("paused:1/1", "resumed:1/1"), run.ends.sRec.events.filter { it.startsWith("paused") || it.startsWith("resumed") })
        assertEquals(10_000L + 20_000_000L + 50_000L, run.ends.rRec.lastDone)
    }

    @Test
    fun theReceiverPausesTheFileThatIsMovingAndResumesIt() {
        val src = tmp.newFolder("src")
        randomFile(src, "a.bin", 10_000)
        randomFile(src, "b.bin", 20_000_000)
        randomFile(src, "c.bin", 50_000)
        val out = tmp.newFolder("out")
        var still = false

        val run = transfer(listOf(slowGroup(src)), out) { e ->
            waitFor("b.bin to be moving") { e.rRec.lastDone > 10_000 + 600_000 }
            assertEquals(true, e.receiver.pauseFile(1, 1, true))
            still = standsStill(e.rRec, 1_200)
            // the sender stopped too, it did not just stop being read
            assertTrue("the sender heard the pause", e.sRec.events.contains("paused:1/1"))
            assertEquals(true, e.receiver.pauseFile(1, 1, false))
        }

        assertClean(run)
        assertTrue("nothing moved while the file was paused", still)
        assertAllArrived(src, out)
        assertEquals(listOf("paused:1/1", "resumed:1/1"), run.ends.sRec.events.filter { it.startsWith("paused") || it.startsWith("resumed") })
        assertEquals(listOf("paused:1/1", "resumed:1/1"), run.ends.rRec.events.filter { it.startsWith("paused") || it.startsWith("resumed") })
    }

    @Test
    fun thePhoneThatDidNotPauseCanResume() {
        val src = tmp.newFolder("src")
        randomFile(src, "a.bin", 10_000)
        randomFile(src, "b.bin", 20_000_000)
        val out = tmp.newFolder("out")
        var stillFirst = false
        var stillSecond = false

        val run = transfer(listOf(slowGroup(src)), out) { e ->
            // the sender pauses, the receiver resumes
            waitFor("b.bin to be moving") { e.rRec.lastDone > 10_000 + 600_000 }
            assertEquals(true, e.sender.pauseFile(1, 1, true))
            stillFirst = standsStill(e.rRec, 600)
            waitFor("the receiver to know it is paused") { e.rRec.events.contains("paused:1/1") }
            assertEquals(true, e.receiver.pauseFile(1, 1, false))
            val resumedAt = e.rRec.lastDone
            waitFor("b.bin to move again") { e.rRec.lastDone > resumedAt + 2_000_000 }
            // and the other way round: the receiver pauses, the sender resumes
            assertEquals(true, e.receiver.pauseFile(1, 1, true))
            stillSecond = standsStill(e.rRec, 600)
            waitFor("the sender to know it is paused") { e.sRec.count("paused:1/1") == 2 }
            assertEquals(true, e.sender.pauseFile(1, 1, false))
        }

        assertClean(run)
        assertTrue(stillFirst)
        assertTrue(stillSecond)
        assertAllArrived(src, out)
        // each phone ends in the same state: resumed
        assertEquals(2, run.ends.rRec.count("paused:1/1"))
        assertEquals(2, run.ends.rRec.count("resumed:1/1"))
        assertEquals(2, run.ends.sRec.count("paused:1/1"))
        assertEquals(2, run.ends.sRec.count("resumed:1/1"))
    }

    @Test
    fun aFileThatHasNotStartedHoldsTheBatchWhenItsTurnComes() {
        val src = tmp.newFolder("src")
        randomFile(src, "a.bin", 10_000)
        randomFile(src, "b.bin", 3_000_000)
        randomFile(src, "c.bin", 200_000)
        val out = tmp.newFolder("out")
        var stoppedAtC = false
        var cStarted = true

        val run = transfer(listOf(slowGroup(src)), out) { e ->
            // c.bin is paused long before its turn
            assertEquals(true, e.receiver.pauseFile(1, 2, true))
            val beforeC = 10_000L + 3_000_000L
            waitFor("the batch to reach c.bin") { e.rRec.events.contains("done:1/1") }
            stoppedAtC = standsStill(e.rRec, 1_000)
            cStarted = e.rRec.lastDone > beforeC || e.rRec.events.contains("done:1/2")
            assertEquals(true, e.sender.pauseFile(1, 2, false))   // resumed by the other phone
        }

        assertClean(run)
        assertTrue("the batch waited at c.bin", stoppedAtC)
        assertFalse("c.bin did not begin while paused", cStarted)
        assertAllArrived(src, out)
        assertEquals(listOf("done:1/0", "done:1/1", "done:1/2"), run.ends.rRec.events.filter { it.startsWith("done") })
    }

    @Test
    fun aLongPauseDoesNotBreakTheConnection() {
        val src = tmp.newFolder("src")
        randomFile(src, "a.bin", 16_000_000)
        val out = tmp.newFolder("out")

        // the sender gives up a connection that moved nothing for 1.5 s, unless something is alive on it: a held file is
        val run = transfer(listOf(slowGroup(src)), out, stallMs = 1_500, beatMs = 200) { e ->
            waitFor("a.bin to be moving") { e.rRec.lastDone > 500_000 }
            assertEquals(true, e.sender.pauseFile(1, 0, true))
            Thread.sleep(4_500)
            assertEquals(true, e.sender.pauseFile(1, 0, false))
        }

        assertClean(run)
        assertAllArrived(src, out)
        assertTrue("the sender kept saying it is alive (${run.ends.sender.beatsSent})", run.ends.sender.beatsSent >= 10)
    }

    @Test
    fun aPausedFileCanBeCancelled() {
        val src = tmp.newFolder("src")
        randomFile(src, "a.bin", 10_000)
        randomFile(src, "b.bin", 20_000_000)
        randomFile(src, "c.bin", 50_000)
        val out = tmp.newFolder("out")

        val run = transfer(listOf(slowGroup(src)), out) { e ->
            waitFor("b.bin to be moving") { e.rRec.lastDone > 10_000 + 600_000 }
            assertEquals(true, e.receiver.pauseFile(1, 1, true))
            waitFor("the sender to hold") { e.sRec.events.contains("paused:1/1") }
            Thread.sleep(300)
            assertEquals(true, e.receiver.cancelFile(1, 1))
        }

        assertClean(run)
        assertEquals(setOf("a.bin", "c.bin"), arrived(out).keys)
        assertEquals(1, run.ends.sRec.count("cancelled:1/1"))
        assertEquals(1, run.ends.rRec.count("cancelled:1/1"))
        assertFalse(run.ends.rRec.events.contains("done:1/1"))
        assertEquals(20_060_000L, run.ends.rRec.lastDone)
    }

    @Test
    fun theSenderCancelsAFileItHasPaused() {
        val src = tmp.newFolder("src")
        randomFile(src, "a.bin", 10_000)
        randomFile(src, "b.bin", 20_000_000)
        randomFile(src, "c.bin", 50_000)
        val out = tmp.newFolder("out")

        val run = transfer(listOf(slowGroup(src)), out) { e ->
            waitFor("b.bin to be moving") { e.rRec.lastDone > 10_000 + 600_000 }
            assertEquals(true, e.sender.pauseFile(1, 1, true))
            Thread.sleep(500)
            assertEquals(true, e.sender.cancelFile(1, 1))
        }

        assertClean(run)
        assertEquals(setOf("a.bin", "c.bin"), arrived(out).keys)
        assertEquals(1, run.ends.rRec.count("cancelled:1/1"))
    }

    @Test
    fun aWholeGroupCanBePaused() {
        // an app with its data is one line on the screen: index -1 holds whichever of its files is moving
        val src = tmp.newFolder("src")
        randomFile(src, "one.bin", 4_000_000)
        randomFile(src, "two.bin", 4_000_000)
        val out = tmp.newFolder("out")
        var still = false

        val run = transfer(listOf(slowGroup(src)), out) { e ->
            waitFor("the group to be moving") { e.rRec.lastDone > 300_000 }
            assertEquals(true, e.receiver.pauseFile(1, -1, true))
            still = standsStill(e.rRec, 1_000)
            assertEquals(true, e.receiver.pauseFile(1, -1, false))
        }

        assertClean(run)
        assertTrue(still)
        assertAllArrived(src, out)
        assertEquals(1, run.ends.sRec.count("paused:1/-1"))
        assertEquals(1, run.ends.sRec.count("resumed:1/-1"))
    }

    @Test
    fun pausingAndResumingAgainAndAgainEndsRight() {
        val src = tmp.newFolder("src")
        randomFile(src, "a.bin", 40_000_000)
        val out = tmp.newFolder("out")

        val run = transfer(listOf(slowGroup(src)), out) { e ->
            waitFor("a.bin to be moving") { e.rRec.lastDone > 200_000 }
            repeat(6) { i ->
                val pauser: FilePauser = if (i % 2 == 0) e.sender else e.receiver
                val resumer: FilePauser = if (i % 3 == 0) e.sender else e.receiver
                assertEquals(true, pauser.pauseFile(1, 0, true))
                Thread.sleep(120)
                assertEquals(true, resumer.pauseFile(1, 0, false))
                Thread.sleep(60)
            }
        }

        assertClean(run)
        assertAllArrived(src, out)
        // whatever the order the taps landed in, both phones end the batch showing the same thing: resumed
        val last = { rec: Rec -> rec.events.lastOrNull { it.startsWith("paused") || it.startsWith("resumed") } }
        assertEquals("resumed:1/0", last(run.ends.sRec))
        assertEquals("resumed:1/0", last(run.ends.rRec))
    }

    @Test
    fun aLineThatCannotBePausedSaysSo() {
        val src = tmp.newFolder("src")
        randomFile(src, "a.bin", 10_000)
        randomFile(src, "b.bin", 3_000_000)
        val out = tmp.newFolder("out")
        var late: Boolean? = null
        var unknownFile: Boolean? = null
        var unknownGroup: Boolean? = null

        val run = transfer(listOf(slowGroup(src)), out) { e ->
            unknownFile = e.receiver.pauseFile(1, 9, true)
            unknownGroup = e.sender.pauseFile(7, 0, true)
            waitFor("a.bin to be in") { e.rRec.events.contains("done:1/0") }
            late = e.receiver.pauseFile(1, 0, true)
        }

        assertClean(run)
        assertEquals("a file that is not in this batch", false, unknownFile)
        assertEquals("a group that is not in this batch", false, unknownGroup)
        assertEquals("a file that is already in cannot be paused", false, late)
        assertNull(run.ends.sRec.events.firstOrNull { it.startsWith("paused") })
    }

    @Test
    fun nothingCanBePausedWhenNoBatchIsMoving() {
        val sender = FileTransferSender("x", emptyList())
        val receiver = FileTransferReceiver(SessionLink("127.0.0.1", 1, "x"), Resolver(tmp.newFolder("o")))
        assertNull(sender.pauseFile(1, 0, true))
        assertNull(receiver.pauseFile(1, 0, true))
    }

    // ------------------------------------------------------------------ two-way sessions

    private class SessionRec : SessionListener {
        val events = CopyOnWriteArrayList<String>()
        val finished = LinkedBlockingQueue<TransferResult>()
        val failures = CopyOnWriteArrayList<Throwable>()
        @Volatile var planned = false
        @Volatile var done = 0L

        override fun onRoundPlan(sending: Boolean, groups: List<GroupOffer>) {
            planned = true
        }

        override fun onFilePaused(sending: Boolean, groupId: Int, fileIndex: Int, paused: Boolean) {
            events.add((if (sending) "send:" else "recv:") + (if (paused) "paused:" else "resumed:") + "$groupId/$fileIndex")
        }

        override fun onProgress(sending: Boolean, doneBytes: Long, totalBytes: Long) {
            done = doneBytes
        }

        override fun onRoundFinished(sending: Boolean, result: TransferResult, offers: List<GroupOffer>) {
            finished.add(result)
        }

        override fun onRoundFailed(sending: Boolean, error: Throwable) {
            failures.add(error)
        }
    }

    @Test
    fun inASessionTheGuestPausesWhatTheHostSendsAndTheHostResumes() {
        val src = tmp.newFolder("hostSrc")
        randomFile(src, "a.bin", 12_000_000)
        val guestOut = tmp.newFolder("guestOut")
        val token = Protocol.newToken()
        val hostRec = SessionRec()
        val guestRec = SessionRec()
        val host = SessionHost(token, listOf(slowGroup(src)), { JavaFileSink(tmp.newFolder("hostOut")) }, { o -> o.map { it.id } }, hostRec)
        toClose.add(AutoCloseable { host.cancel() })
        val port = host.start()
        thread(isDaemon = true) { runCatching { host.run(10_000) } }
        val guest = SessionGuest(SessionLink("127.0.0.1", port, token), { JavaFileSink(guestOut) }, { o -> o.map { it.id } }, guestRec)
        toClose.add(AutoCloseable { guest.cancel() })
        thread(isDaemon = true) { runCatching { guest.run() } }

        waitFor("the guest to be receiving") { guestRec.planned && guestRec.done > 300_000 }
        assertEquals(true, guest.pauseFile(1, 0, true))
        waitFor("the host to hold") { hostRec.events.contains("send:paused:1/0") }
        Thread.sleep(400)
        val held = guestRec.done
        Thread.sleep(1_000)
        assertEquals("the bytes stood still while paused", held, guestRec.done)
        assertEquals(true, host.pauseFile(1, 0, false))

        val result = guestRec.finished.poll(20, TimeUnit.SECONDS)
        assertNotNull("the batch did not finish; failures=${guestRec.failures}", result)
        assertTrue(result!!.ok)
        assertArrayEquals(File(src, "a.bin").readBytes(), File(guestOut, "a.bin").readBytes())
        assertEquals(listOf("recv:paused:1/0", "recv:resumed:1/0"), guestRec.events.toList())
        assertEquals(listOf("send:paused:1/0", "send:resumed:1/0"), hostRec.events.toList())
        // nothing is moving any more
        val until = System.nanoTime() + 5_000_000_000L
        while ((host.pauseFile(1, 0, true) != null || guest.pauseFile(1, 0, true) != null) && System.nanoTime() < until) Thread.sleep(20)
        assertNull(host.pauseFile(1, 0, true))
        assertNull(guest.pauseFile(1, 0, true))
    }
}
