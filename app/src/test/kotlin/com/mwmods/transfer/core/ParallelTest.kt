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
import java.io.IOException
import java.io.OutputStream
import java.util.Random
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * Several files move at the same time over the one connection (how many is a setting on each phone; the smaller number
 * counts). These run real transfers over a loopback socket.
 */
class ParallelTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val toClose = ArrayList<AutoCloseable>()

    @After
    fun cleanUp() {
        toClose.forEach { runCatching { it.close() } }
    }

    private class Rec : TransferListener {
        val events = CopyOnWriteArrayList<String>()
        val lines = ConcurrentHashMap<String, Long>()
        @Volatile var lastDone = -1L
        @Volatile var plan = false

        override fun onPlan(groups: List<GroupOffer>) {
            plan = true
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
        }

        override fun onLinesProgress(lines: List<LineProgress>) {
            for (l in lines) this.lines["${l.groupId}:${l.fileIndex}"] = l.doneBytes
        }

        fun count(event: String) = events.count { it == event }
    }

    private class Ends(val sender: FileTransferSender, val receiver: FileTransferReceiver, val sRec: Rec, val rRec: Rec)

    private class Run(val result: TransferResult?, val ends: Ends, val senderError: Throwable?, val receiverError: Throwable?, val scriptError: Throwable?)

    private fun randomFile(dir: File, rel: String, size: Int): File {
        val f = File(dir, rel)
        f.parentFile?.mkdirs()
        val bytes = ByteArray(size)
        Random(size.toLong() * 31 + rel.hashCode()).nextBytes(bytes)
        f.writeBytes(bytes)
        return f
    }

    /** Hands its bytes out slowly (about 30 MB/s each), so several files really are moving at the same moment. */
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
        out.walkTopDown().filter { it.isFile && !JavaFileSink.isPartName(it.name) }
            .associate { it.relativeTo(out).invariantSeparatorsPath to it.readBytes() }

    private class Resolver(val root: File, val ledgerInUse: MemoryLedger = MemoryLedger(), val wrap: (FileSink) -> FileSink = { it }) : DestinationResolver {
        override fun sinkFor(group: GroupOffer): FileSink = wrap(JavaFileSink(root, resumable = true))
        override fun ledger(): ResumeLedger = ledgerInUse
    }

    private fun waitFor(what: String, seconds: Long = 20, cond: () -> Boolean) {
        val until = System.nanoTime() + seconds * 1_000_000_000L
        while (!cond()) {
            if (System.nanoTime() > until) throw AssertionError("timed out waiting for: $what")
            Thread.sleep(10)
        }
    }

    /** One batch from a sender (allowing [sendLanes] files at once) to a receiver (allowing [receiveLanes]). */
    private fun transfer(
        groups: List<SendGroup>,
        resolver: Resolver,
        sendLanes: Int,
        receiveLanes: Int,
        stallMs: Long = 8_000,
        script: (Ends) -> Unit = {}
    ): Run {
        val sRec = Rec()
        val rRec = Rec()
        val token = Protocol.newToken()
        val sender = FileTransferSender(token, groups, sRec, stallTimeoutMs = stallMs, holdBeatMs = 200, parallelFiles = sendLanes)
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
        val receiver = FileTransferReceiver(SessionLink("127.0.0.1", port, token), resolver, { o -> o.map { it.id } }, rRec, receiveLanes)
        toClose.add(AutoCloseable { receiver.cancel() })
        val ends = Ends(sender, receiver, sRec, rRec)
        var scriptError: Throwable? = null
        val scriptThread = thread(isDaemon = true, name = "parallel-script") {
            try {
                waitFor("both phones to know the plan") { sRec.plan && rRec.plan }
                script(ends)
            } catch (e: Throwable) {
                scriptError = e
                // do not leave the transfer waiting for a tap that will never come
                for (f in 0..9) {
                    runCatching { ends.sender.pauseFile(1, f, false) }
                    runCatching { ends.receiver.pauseFile(1, f, false) }
                }
            }
        }
        var result: TransferResult? = null
        var receiverError: Throwable? = null
        try {
            result = receiver.receive()
        } catch (e: Throwable) {
            receiverError = e
        }
        senderThread.join(20_000)
        scriptThread.join(20_000)
        return Run(result, ends, senderError, receiverError, scriptError)
    }

    private fun assertClean(run: Run) {
        run.scriptError?.let { throw AssertionError("the script failed: $it", it) }
        assertNull("sender failed: ${run.senderError}", run.senderError)
        assertNull("receiver failed: ${run.receiverError}", run.receiverError)
        assertTrue(run.result!!.ok)
    }

    private fun assertAllArrived(src: File, out: File, except: Set<String> = emptySet()) {
        val got = arrived(out)
        val names = src.walkTopDown().filter { it.isFile }.map { it.relativeTo(src).invariantSeparatorsPath }.toSet() - except
        assertEquals(names, got.keys)
        for (n in names) assertArrayEquals("$n arrived damaged", File(src, n).readBytes(), got[n])
    }

    private fun mixedFiles(src: File) {
        randomFile(src, "a.bin", 3_000_000)
        randomFile(src, "b.bin", 2_500_000)
        randomFile(src, "empty.txt", 0)
        randomFile(src, "c.bin", 4_000_000)
        randomFile(src, "tiny.txt", 17)
        randomFile(src, "d.bin", 1_200_000)
        randomFile(src, "sub/e.bin", 3_300_000)
        randomFile(src, "f.bin", 700_000)
    }

    @Test
    fun filesMoveTogether_forEveryNumber() {
        for (lanes in 1..4) {
            val src = tmp.newFolder("src$lanes")
            mixedFiles(src)
            val out = tmp.newFolder("out$lanes")
            val run = transfer(listOf(slowGroup(src)), Resolver(out), lanes, lanes)
            assertClean(run)
            assertAllArrived(src, out)
            assertEquals("files at the same moment with $lanes lanes", lanes, run.ends.sender.peakRunning)
            if (lanes > 1) assertTrue("the receiver had several files open", run.ends.receiver.peakOpen >= 2)
            assertEquals(8, run.ends.rRec.events.count { it.startsWith("done:") })
        }
    }

    @Test
    fun theSmallerNumberOfTheTwoPhonesCounts() {
        val src = tmp.newFolder("src")
        mixedFiles(src)
        val out = tmp.newFolder("out")
        val a = transfer(listOf(slowGroup(src)), Resolver(out), sendLanes = 4, receiveLanes = 2)
        assertClean(a)
        assertEquals(2, a.ends.sender.peakRunning)

        val src2 = tmp.newFolder("src2")
        mixedFiles(src2)
        val out2 = tmp.newFolder("out2")
        val b = transfer(listOf(slowGroup(src2)), Resolver(out2), sendLanes = 2, receiveLanes = 4)
        assertClean(b)
        assertEquals(2, b.ends.sender.peakRunning)
        assertAllArrived(src2, out2)
    }

    @Test
    fun everyLineOfTheListEndsComplete_oneLinePerFileAndOnePerGroup() {
        val src = tmp.newFolder("src")
        mixedFiles(src)
        val obb = tmp.newFolder("obb")
        randomFile(obb, "main.obb", 900_000)
        randomFile(obb, "patch.obb", 400_000)
        randomFile(obb, "empty.dat", 0)
        val game = SendGroup(
            2, GroupKind.OBB, "Game — data", mapOf(Meta.PACKAGE to "com.example.game"),
            JavaFileSource.fromDirectory(obb).map { SlowSource(it) }
        )
        val out = tmp.newFolder("out")
        val run = transfer(listOf(slowGroup(src), game), Resolver(out), 3, 3)
        assertClean(run)
        val sizes = HashMap<String, Long>()
        JavaFileSource.fromDirectory(src).forEachIndexed { i, f -> sizes["1:$i"] = f.size }
        sizes["2:-1"] = 900_000L + 400_000L
        for (rec in listOf(run.ends.sRec, run.ends.rRec)) {
            assertEquals(sizes.keys, rec.lines.keys)
            for ((key, size) in sizes) assertEquals("line $key", size, rec.lines[key])
        }
    }

    @Test
    fun cancellingOneOfThreeMovingFilesLeavesTheOthersWhole() {
        for (fromReceiver in listOf(true, false)) {
            val src = tmp.newFolder("src$fromReceiver")
            for (n in 0..4) randomFile(src, "f$n.bin", 6_000_000)
            val out = tmp.newFolder("out$fromReceiver")
            val run = transfer(listOf(slowGroup(src)), Resolver(out), 3, 3) { e ->
                waitFor("three files to be moving") { e.sender.peakRunning == 3 && e.rRec.lastDone > 2_000_000 }
                val who: FileCanceller = if (fromReceiver) e.receiver else e.sender
                assertEquals(true, who.cancelFile(1, 1))
            }
            assertClean(run)
            assertAllArrived(src, out, except = setOf("f1.bin"))
            assertEquals(1, run.ends.sRec.count("cancelled:1/1"))
            assertEquals(1, run.ends.rRec.count("cancelled:1/1"))
            assertEquals(4, run.ends.rRec.events.count { it.startsWith("done:") })
            for (rec in listOf(run.ends.sRec, run.ends.rRec)) assertEquals(6_000_000L, rec.lines["1:1"])
        }
    }

    @Test
    fun aPausedFileDoesNotHoldTheOthers_andGivesItsPlaceUp() {
        for (fromReceiver in listOf(true, false)) {
            val src = tmp.newFolder("src$fromReceiver")
            for (n in 0..4) randomFile(src, "f$n.bin", 12_000_000)
            val out = tmp.newFolder("out$fromReceiver")
            val run = transfer(listOf(slowGroup(src)), Resolver(out), 2, 2) { e ->
                waitFor("f0 and f1 to be moving") { e.sender.peakRunning == 2 && e.rRec.lastDone > 1_500_000 }
                val who: FilePauser = if (fromReceiver) e.receiver else e.sender
                assertEquals(true, who.pauseFile(1, 1, true))
                // the four others still get through while f1 waits half way
                waitFor("the others to finish") {
                    listOf(0, 2, 3, 4).all { e.rRec.events.contains("done:1/$it") }
                }
                assertFalse("the paused file is not done", e.rRec.events.contains("done:1/1"))
                assertEquals(true, who.pauseFile(1, 1, false))
            }
            assertClean(run)
            assertAllArrived(src, out)
            // more than two files were begun while f1 waited, so it really gave its place up
            assertTrue(run.ends.rRec.events.contains("done:1/1"))
        }
    }

    @Test
    fun aPausedFileThatHasNotBegunIsPassedOver() {
        val src = tmp.newFolder("src")
        for (n in 0..3) randomFile(src, "f$n.bin", 4_000_000)
        val out = tmp.newFolder("out")
        val run = transfer(listOf(slowGroup(src)), Resolver(out), 1, 1) { e ->
            assertEquals(true, e.receiver.pauseFile(1, 1, true))   // f1 has not begun: f0 is moving
            waitFor("f0, f2 and f3 to be through") { listOf(0, 2, 3).all { e.rRec.events.contains("done:1/$it") } }
            assertFalse(e.rRec.events.contains("done:1/1"))
            assertEquals(true, e.receiver.pauseFile(1, 1, false))
        }
        assertClean(run)
        assertAllArrived(src, out)
    }

    @Test
    fun everythingPaused_theConnectionStaysAlive() {
        val src = tmp.newFolder("src")
        randomFile(src, "a.bin", 9_000_000)
        randomFile(src, "b.bin", 9_000_000)
        val out = tmp.newFolder("out")
        // 1.5 s without a byte would end the connection, unless the sender says it is still there
        val run = transfer(listOf(slowGroup(src)), Resolver(out), 2, 2, stallMs = 1_500) { e ->
            waitFor("both to be moving") { e.sender.peakRunning == 2 && e.rRec.lastDone > 1_000_000 }
            e.sender.pauseFile(1, 0, true)
            e.sender.pauseFile(1, 1, true)
            Thread.sleep(3_500)
            e.receiver.pauseFile(1, 0, false)
            e.receiver.pauseFile(1, 1, false)
        }
        assertClean(run)
        assertAllArrived(src, out)
        assertTrue("beats kept it alive (${run.ends.sender.beatsSent})", run.ends.sender.beatsSent >= 8)
    }

    @Test
    fun aBrokenBatchCarriesOn_andEveryFileIsWhole() {
        val src = tmp.newFolder("src")
        mixedFiles(src)
        randomFile(src, "g.bin", 6_000_000)
        val out = tmp.newFolder("out")
        val resolver = Resolver(out)
        val first = transfer(listOf(slowGroup(src)), resolver, 3, 3) { e ->
            waitFor("a good part to be through") { e.rRec.lastDone > 8_000_000 }
            e.receiver.cancel()   // like a dropped Wi-Fi
        }
        assertNotNull("the first try broke", first.receiverError ?: first.senderError)
        val second = transfer(listOf(slowGroup(src)), resolver, 3, 3)
        assertClean(second)
        assertAllArrived(src, out)
        assertEquals("every file is reported done by the second try, also those already whole", 9, second.ends.rRec.events.count { it.startsWith("done:") })
    }

    @Test
    fun manySmallFilesAtOnce() {
        val src = tmp.newFolder("src")
        val rnd = Random(7)
        for (n in 0 until 300) randomFile(src, "d${n % 7}/f$n.dat", if (n % 11 == 0) 0 else rnd.nextInt(30_000))
        val out = tmp.newFolder("out")
        val group = SendGroup(1, GroupKind.FILE, "Files", emptyMap(), JavaFileSource.fromDirectory(src))
        val run = transfer(listOf(group), Resolver(out), 4, 4)
        assertClean(run)
        assertAllArrived(src, out)
        assertEquals(300, run.ends.rRec.lines.size)
    }

    @Test
    fun aFileThatCannotBeWrittenStopsTheTransferInsteadOfHangingIt() {
        val src = tmp.newFolder("src")
        for (n in 0..3) randomFile(src, "f$n.bin", 3_000_000)
        val out = tmp.newFolder("out")
        val broken = Resolver(out) { inner ->
            object : FileSink by inner {
                override fun open(relPath: String): OutputStream {
                    if (relPath == "f2.bin") throw IOException("disk full")
                    return inner.open(relPath)
                }
            }
        }
        val run = transfer(listOf(slowGroup(src)), broken, 3, 3)
        assertNotNull(run.receiverError)
        assertTrue(run.receiverError.toString(), run.receiverError is IOException)
        assertNotNull("the sender noticed", run.senderError)
    }

    @Test
    fun cancellingTheWholeTransferEndsBothSidesAtOnce() {
        repeat(5) { round ->
            val src = tmp.newFolder("src$round")
            for (n in 0..3) randomFile(src, "f$n.bin", 8_000_000)
            val out = tmp.newFolder("out$round")
            val started = System.nanoTime()
            val run = transfer(listOf(slowGroup(src)), Resolver(out), 4, 4) { e ->
                waitFor("files to be moving") { e.rRec.lastDone > 1_500_000 }
                if (round % 2 == 0) e.sender.cancel() else e.receiver.cancel()
            }
            assertNotNull(run.receiverError)
            assertTrue("both sides ended quickly", (System.nanoTime() - started) / 1_000_000_000L < 15)
        }
    }

    @Test
    fun oneLaneIsTheOldOneAfterTheOtherOrder() {
        val src = tmp.newFolder("src")
        for (n in 0..3) randomFile(src, "f$n.bin", 1_000_000)
        val out = tmp.newFolder("out")
        val run = transfer(listOf(slowGroup(src)), Resolver(out), 1, 1)
        assertClean(run)
        assertEquals(1, run.ends.sender.peakRunning)
        assertEquals((0..3).map { "done:1/$it" }, run.ends.rRec.events.filter { it.startsWith("done:") })
    }
}
