// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.core

import org.junit.After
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
 * The progress screen shows one line per file under the main bar. The lines come from the plan (what was accepted), and
 * each line's own number of bytes that are in is reported by the transfer (several files move at once), so these tests
 * check that bookkeeping against real transfers, including one that broke and carried on.
 */
class BatchPlanTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val toClose = ArrayList<AutoCloseable>()

    @After
    fun cleanUp() {
        toClose.forEach { runCatching { it.close() } }
    }

    private fun offer(id: Int, kind: GroupKind, title: String, meta: Map<String, String>, vararg files: Pair<String, Long>) =
        GroupOffer(id, kind, title, meta, files.map { FileEntry(it.first, it.second) })

    @Test
    fun files_are_a_line_each_and_an_app_is_one_line() {
        val plan = listOf(
            offer(1, GroupKind.FILE, "ملفات", emptyMap(), "photo.jpg" to 100L, "Movies/empty.bin" to 0L, "Movies/clip.mp4" to 50L),
            offer(
                2, GroupKind.APP, "com.example.game",
                mapOf(Meta.PACKAGE to "com.example.game", Meta.LABEL to "Example Game", Meta.ICON to "AAAA"),
                "base.apk" to 30L, "split_config.apk" to 20L
            ),
            offer(3, GroupKind.OBB, "Example Game — OBB", mapOf(Meta.PACKAGE to "com.example.game"), "main.1.com.example.game.obb" to 400L)
        )
        val items = BatchPlan.items(plan)

        assertEquals(listOf("photo.jpg", "empty.bin", "clip.mp4", "Example Game", "Example Game — OBB"), items.map { it.title })
        assertEquals(listOf(0L, 100L, 100L, 150L, 200L), items.map { it.start })
        assertEquals(listOf(100L, 0L, 50L, 50L, 400L), items.map { it.size })
        assertEquals(600L, BatchPlan.totalBytes(items))
        assertEquals(listOf(0, 1, 2, -1, -1), items.map { it.fileIndex })
        assertEquals(listOf<String?>(null, null, null, "com.example.game", "com.example.game"), items.map { it.packageName })
        assertEquals("AAAA", items[3].icon)
        assertEquals(5, items.map { it.key }.toSet().size)   // keys are unique (the list needs that)

        // nothing reached yet: no line is in, not even the empty one
        assertTrue(items.none { it.isComplete })
        assertEquals(0f, items[1].fraction, 0f)

        // photo done, the empty file reached, clip.mp4 is 30 of 50 in; the game has not been reached
        val moved = BatchPlan.withProgress(items, listOf(LineProgress(1, 0, 100, 0), LineProgress(1, 1, 0, 1), LineProgress(1, 2, 30, 2)))
        assertEquals(100L, moved[0].doneBytes)
        assertTrue(moved[0].isComplete)
        assertTrue(moved[1].isComplete)
        assertEquals(1f, moved[1].fraction, 0f)
        assertEquals(30L, moved[2].doneBytes)
        assertEquals(0.6f, moved[2].fraction, 0.0001f)
        assertFalse(moved[2].isComplete)
        assertEquals(0L, moved[3].doneBytes)
        assertFalse(moved[3].isComplete)
        assertEquals(2, BatchPlan.firstOpen(moved))   // clip.mp4 is the first line that still has work

        // the same news again changes nothing (the same list comes back); a wrong position is found by the line's key
        assertTrue(BatchPlan.withProgress(moved, listOf(LineProgress(1, 2, 30, 2))) === moved)
        assertTrue(BatchPlan.withProgress(moved, emptyList()) === moved)
        assertEquals(50L, BatchPlan.withProgress(items, listOf(LineProgress(2, -1, 50, -1)))[3].doneBytes)
        assertTrue(BatchPlan.withProgress(items, listOf(LineProgress(9, 9, 1, 9))) === items)

        // files that move at the same time are not reached one after the other: the last file can be ahead of the first
        val together = BatchPlan.withProgress(items, listOf(LineProgress(1, 2, 20, 2), LineProgress(1, 0, 60, 0), LineProgress(2, -1, 10, 3)))
        assertEquals(listOf(60L, 0L, 20L, 10L, 0L), together.map { it.doneBytes })
        assertEquals(0, BatchPlan.firstOpen(together))
        val all = BatchPlan.withProgress(items, items.mapIndexed { i, it -> LineProgress(it.groupId, it.fileIndex, it.size, i) })
        assertTrue(all.all { it.isComplete })
        assertEquals(all.size - 1, BatchPlan.firstOpen(all))   // everything is in: the list stays at the end
    }

    @Test
    fun an_empty_plan_is_harmless() {
        assertTrue(BatchPlan.items(emptyList()).isEmpty())
        assertEquals(0L, BatchPlan.totalBytes(emptyList()))
        assertEquals(0, BatchPlan.firstOpen(emptyList()))
        assertFalse(BatchPlan.holding(emptyList()))
        assertEquals(0, BatchPlan.live(emptyList()).count)
    }

    // ------------------------------------------------------------------ against real transfers

    private class Recorder : TransferListener {
        @Volatile var plan: List<GroupOffer>? = null
        @Volatile var plans = 0
        /** groupId, fileIndex, done, total */
        val progress = CopyOnWriteArrayList<LongArray>()
        val lines = CopyOnWriteArrayList<LineProgress>()

        override fun onPlan(groups: List<GroupOffer>) {
            plan = groups
            plans++
        }

        override fun onProgress(groupId: Int, fileIndex: Int, doneBytes: Long, totalBytes: Long) {
            progress.add(longArrayOf(groupId.toLong(), fileIndex.toLong(), doneBytes, totalBytes))
        }

        override fun onLinesProgress(lines: List<LineProgress>) {
            this.lines.addAll(lines)
        }
    }

    /** Every progress call the receiver made must agree with the lines worked out from the plan. */
    private fun assertLinesFollowTheTransfer(rec: Recorder) {
        assertNotNull(rec.plan)
        val items = BatchPlan.items(rec.plan!!)
        val total = BatchPlan.totalBytes(items)
        assertTrue(rec.progress.isNotEmpty())
        var lastDone = -1L
        for (p in rec.progress) {
            assertEquals("the batch total", total, p[3])
            assertTrue("progress never goes back", p[2] >= lastDone)
            lastDone = p[2]
        }
        assertEquals(total, lastDone)

        // the lines, replayed the way the screen takes them in
        var shown = items
        val lastOfLine = HashMap<String, Long>()
        for (line in rec.lines) {
            val item = items[line.line]
            assertEquals("the line is where the plan says", item.key, "${line.groupId}:${line.fileIndex}")
            assertTrue("done ${line.doneBytes} must sit inside its line of ${item.size}", line.doneBytes in 0..item.size)
            assertTrue("a line never goes back", line.doneBytes >= (lastOfLine[item.key] ?: 0L))
            lastOfLine[item.key] = line.doneBytes
            shown = BatchPlan.withProgress(shown, listOf(line))
        }
        assertTrue("every line ends complete", shown.all { it.isComplete })
        assertEquals(total, BatchPlan.live(shown).doneBytes)
        assertEquals(items.size, BatchPlan.live(shown).finished)
    }

    private fun randomFile(dir: File, rel: String, size: Int): File {
        val f = File(dir, rel)
        f.parentFile?.mkdirs()
        val bytes = ByteArray(size)
        Random(size.toLong()).nextBytes(bytes)
        f.writeBytes(bytes)
        return f
    }

    private class Resolver(val root: File, val ledgerInUse: ResumeLedger) : DestinationResolver {
        override fun sinkFor(group: GroupOffer): FileSink = JavaFileSink(root, resumable = true)
        override fun ledger(): ResumeLedger = ledgerInUse
    }

    private class Attempt(val sender: FileTransferSender, val port: Int, val token: String) {
        val thread: Thread = thread(isDaemon = true) {
            try {
                sender.serveOnce(10_000)
            } catch (e: Throwable) {
                // the receiver side of the test looks at what happened
            }
        }
    }

    private fun startSender(groups: List<SendGroup>): Attempt {
        val token = Protocol.newToken()
        val sender = FileTransferSender(token, groups, stallTimeoutMs = 3_000)
        return Attempt(sender, sender.start(), token)
    }

    @Test
    fun lines_agree_with_a_real_transfer_of_files_and_game_data() {
        val src = tmp.newFolder("src")
        randomFile(src, "a.txt", 100)
        randomFile(src, "empty.bin", 0)
        randomFile(src, "sub/big.bin", 2 * 1024 * 1024 + 17)
        randomFile(src, "z-last.bin", 70_000)
        val obbSrc = tmp.newFolder("obbsrc")
        randomFile(obbSrc, "main.5.com.example.game.obb", 700_000)
        randomFile(obbSrc, "patch.5.com.example.game.obb", 30_000)
        val groups = listOf(
            SendGroup(1, GroupKind.FILE, "Files", emptyMap(), JavaFileSource.fromDirectory(src)),
            SendGroup(
                2, GroupKind.OBB, "Game OBB",
                mapOf(Meta.PACKAGE to "com.example.game", Meta.VERSION_CODE to "5"),
                JavaFileSource.fromDirectory(obbSrc)
            )
        )
        val outFiles = tmp.newFolder("outFiles")
        val outObb = tmp.newFolder("outObb")
        val resolver = DestinationResolver { g -> if (g.kind == GroupKind.FILE) JavaFileSink(outFiles) else JavaFileSink(outObb, overwrite = true) }

        val a = startSender(groups)
        val rec = Recorder()
        val result = FileTransferReceiver(SessionLink("127.0.0.1", a.port, a.token), resolver, listener = rec).receive()
        a.thread.join(15_000)

        assertTrue(result.ok)
        assertEquals(1, rec.plans)
        // 4 files + the OBB group as one line
        assertEquals(5, BatchPlan.items(rec.plan!!).size)
        assertLinesFollowTheTransfer(rec)
    }

    @Test
    fun only_what_was_accepted_is_in_the_plan() {
        val src = tmp.newFolder("src")
        randomFile(src, "one.bin", 10_000)
        val obbSrc = tmp.newFolder("obbsrc")
        randomFile(obbSrc, "main.1.com.example.game.obb", 50_000)
        val groups = listOf(
            SendGroup(1, GroupKind.FILE, "Files", emptyMap(), JavaFileSource.fromDirectory(src)),
            SendGroup(2, GroupKind.OBB, "Game OBB", mapOf(Meta.PACKAGE to "com.example.game"), JavaFileSource.fromDirectory(obbSrc))
        )
        val out = tmp.newFolder("out")
        val a = startSender(groups)
        val rec = Recorder()
        val result = FileTransferReceiver(
            SessionLink("127.0.0.1", a.port, a.token),
            DestinationResolver { JavaFileSink(out) },
            chooser = { offers -> offers.filter { it.kind == GroupKind.FILE }.map { it.id } },   // the OBB is declined
            listener = rec
        ).receive()
        a.thread.join(15_000)

        assertTrue(result.ok)
        assertEquals(listOf("one.bin"), BatchPlan.items(rec.plan!!).map { it.title })
        assertLinesFollowTheTransfer(rec)
    }

    @Test
    fun a_declined_batch_has_no_plan() {
        val src = tmp.newFolder("src")
        randomFile(src, "one.bin", 1_000)
        val a = startSender(listOf(SendGroup(1, GroupKind.FILE, "Files", emptyMap(), JavaFileSource.fromDirectory(src))))
        val rec = Recorder()
        FileTransferReceiver(
            SessionLink("127.0.0.1", a.port, a.token),
            DestinationResolver { JavaFileSink(tmp.newFolder("out")) },
            chooser = { emptyList() },
            listener = rec
        ).receive()
        a.thread.join(15_000)
        assertNull(rec.plan)
        assertEquals(0, rec.plans)
    }

    @Test
    fun lines_stay_right_when_a_broken_batch_carries_on() {
        val src = tmp.newFolder("src")
        randomFile(src, "a.bin", 200_000)
        randomFile(src, "b-empty.bin", 0)
        randomFile(src, "c.bin", 2_000_000)
        randomFile(src, "d.bin", 300_000)
        val out = tmp.newFolder("out")
        val resolver = Resolver(out, MemoryLedger())
        val groups = { listOf(SendGroup(1, GroupKind.FILE, "Files", emptyMap(), JavaFileSource.fromDirectory(src))) }

        // first try: cut in the middle of c.bin
        val first = startSender(groups())
        val proxy1 = FlakyProxy(first.port)
        toClose.add(proxy1)
        proxy1.cutAfter(900_000)
        val rec1 = Recorder()
        try {
            FileTransferReceiver(SessionLink("127.0.0.1", proxy1.port, first.token), resolver, listener = rec1).receive()
            throw AssertionError("the first try must break")
        } catch (e: java.io.IOException) {
            first.sender.cancel()
        }
        assertEquals(1, rec1.plans)

        // second try: a.bin is already there, c.bin goes on from where it stopped
        val second = startSender(groups())
        val rec2 = Recorder()
        val result = FileTransferReceiver(SessionLink("127.0.0.1", second.port, second.token), resolver, listener = rec2).receive()
        second.thread.join(15_000)
        assertTrue(result.ok)

        // the same list both times, so the screen keeps it while the batch is tried again
        assertEquals(BatchPlan.items(rec1.plan!!), BatchPlan.items(rec2.plan!!))
        assertLinesFollowTheTransfer(rec2)
    }

    @Test
    fun cancelledLinesLeaveTheWorkButStayInTheByteCount() {
        val plan = listOf(
            offer(1, GroupKind.FILE, "ملفات", emptyMap(), "a.bin" to 100L, "b.bin" to 300L, "c.bin" to 50L),
            offer(2, GroupKind.OBB, "Game", mapOf(Meta.PACKAGE to "com.example.game"), "x.obb" to 200L, "y.obb" to 100L)
        )
        val items = BatchPlan.items(plan)
        assertEquals(listOf(1, 1, 1, 2), items.map { it.fileCount })
        assertEquals(2, items[3].fileCount)

        // a.bin is in, b.bin is half in, the others have not been reached
        val half = items.mapIndexed { i, it -> it.copy(done = longArrayOf(100, 150, -1, -1)[i]) }

        // nothing cancelled: the live numbers are the plain ones
        val plain = BatchPlan.live(half)
        assertEquals(750L, plain.totalBytes)
        assertEquals(250L, plain.doneBytes)
        assertEquals(1, plain.finished)
        assertEquals(4, plain.count)

        // b.bin (the file moving now, 150 of 300 in) is cancelled: it is not part of the work any more
        val cancelled = BatchPlan.withCancelled(half, 1, 1)
        assertTrue(cancelled[1].cancelled)
        assertFalse(cancelled[0].cancelled)
        val moving = BatchPlan.live(cancelled)
        assertEquals(450L, moving.totalBytes)
        assertEquals(100L, moving.doneBytes)   // only a.bin
        assertEquals(1, moving.finished)
        assertEquals(3, moving.count)
        // the bytes of a cancelled file pass all the same, so every line that is left ends complete
        val finished = cancelled.map { it.copy(done = it.size) }
        val end = BatchPlan.live(finished)
        assertEquals(450L, end.totalBytes)
        assertEquals(450L, end.doneBytes)
        assertEquals(3, end.finished)
        assertEquals(1f, end.fraction, 0f)

        // a group is one line: cancelling any of its files marks it, and nothing else
        val game = BatchPlan.withCancelled(items, 2, 1)
        assertTrue(game[3].cancelled)
        assertEquals(3, game.count { !it.cancelled })
        // the list follows the first line that still has work, not a cancelled one
        assertEquals(1, BatchPlan.firstOpen(BatchPlan.withProgress(items, listOf(LineProgress(1, 0, 100, 0)))))
        assertEquals(2, BatchPlan.firstOpen(BatchPlan.withProgress(cancelled, listOf(LineProgress(1, 0, 100, 0)))))
        // asking again, or about a file that is not there, changes nothing (the same list comes back)
        assertTrue(BatchPlan.withCancelled(cancelled, 1, 1) === cancelled)
        assertTrue(BatchPlan.withCancelled(items, 7, 0) === items)

        // marking and un-marking by key; the layout is the same whatever was cancelled
        val back = BatchPlan.withCancelledKey(cancelled, items[1].key, false)
        assertEquals(half, back)
        assertTrue(BatchPlan.sameLayout(items, cancelled))
        assertFalse(BatchPlan.sameLayout(items, items.dropLast(1)))
        // everything cancelled: nothing is left to do, and the fraction is a plain 0 (no division by zero)
        val none = BatchPlan.live(items.map { it.copy(cancelled = true, done = 100) })
        assertEquals(0L, none.totalBytes)
        assertEquals(0f, none.fraction, 0f)
    }
    @Test
    fun a_line_can_be_paused_and_resumed() {
        val plan = listOf(
            offer(1, GroupKind.FILE, "Files", emptyMap(), "a.bin" to 100L, "b.bin" to 300L),
            offer(2, GroupKind.OBB, "Game", mapOf(Meta.PACKAGE to "com.example.game"), "x.obb" to 200L, "y.obb" to 150L)
        )
        val items = BatchPlan.items(plan)
        assertEquals(listOf(1, 1, 2), listOf(items[0].fileCount, items[1].fileCount, items[2].fileCount))
        assertTrue(items.none { it.paused })

        // a file is its own line, a game is one line addressed with file index -1
        val b = BatchPlan.withPaused(items, 1, 1, true)
        assertTrue(b[1].paused)
        assertFalse(b[0].paused)
        assertFalse(b[2].paused)
        val game = BatchPlan.withPaused(items, 2, -1, true)
        assertTrue(game[2].paused)
        // one of the game's own files is not a line of its own: nothing to mark
        assertTrue(BatchPlan.withPaused(items, 2, 1, true) === items)

        // the same state again, or a line that is not in the batch, changes nothing (the same list comes back)
        assertTrue(BatchPlan.withPaused(b, 1, 1, true) === b)
        assertTrue(BatchPlan.withPaused(items, 1, 1, false) === items)
        assertTrue(BatchPlan.withPaused(items, 7, 0, true) === items)

        // by key, and back again
        val byKey = BatchPlan.withPausedKey(items, items[1].key, true)
        assertEquals(b, byKey)
        assertEquals(items, BatchPlan.withPausedKey(byKey, items[1].key, false))

        // a pause is not part of what the line IS: the layout is the same, and what is done stays counted
        assertTrue(BatchPlan.sameLayout(items, b))
        val partway = BatchPlan.withProgress(items, listOf(LineProgress(1, 0, 100, 0), LineProgress(1, 1, 150, 1)))
        val partwayPaused = BatchPlan.withPaused(partway, 1, 1, true)
        assertEquals(BatchPlan.live(partway).doneBytes, BatchPlan.live(partwayPaused).doneBytes)
        assertEquals(BatchPlan.live(partway).totalBytes, BatchPlan.live(partwayPaused).totalBytes)

        // the batch only waits when nothing is left that can move: a paused file does not hold the others
        assertFalse(BatchPlan.holding(partwayPaused))   // the game lines are not paused
        val everyOpenPaused = BatchPlan.withPaused(BatchPlan.withPaused(partwayPaused, 2, -1, true), 1, 0, true)
        assertFalse("a.bin is in, a pause on it holds nothing", BatchPlan.holding(partwayPaused))
        val onlyOpenLines = BatchPlan.withPaused(BatchPlan.withPaused(everyOpenPaused, 2, -1, true), 1, 1, true)
        assertTrue(BatchPlan.holding(onlyOpenLines))
        assertFalse(BatchPlan.holding(BatchPlan.withPaused(onlyOpenLines, 2, -1, false)))
        // a cancelled line is no work either
        assertTrue(BatchPlan.holding(BatchPlan.withCancelledKey(BatchPlan.withPaused(onlyOpenLines, 2, -1, false), items[2].key, true)))

        // a round that starts over holds nothing
        val two = BatchPlan.withPaused(b, 2, -1, true)
        assertTrue(BatchPlan.withoutPaused(two).none { it.paused })
        assertTrue(BatchPlan.withoutPaused(items) === items)
        assertEquals(items, BatchPlan.withoutPaused(two))
    }
}
