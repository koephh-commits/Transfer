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
 * The receiving screen shows one progress line per file under the main bar. The lines are worked out from the plan
 * (what was accepted) and the batch's running byte count alone, so these tests check that arithmetic against real
 * transfers, including one that broke and carried on.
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

        // 130 bytes in: photo done, the empty file passed, clip.mp4 is 30 of 50 in
        assertEquals(100L, items[0].doneOf(130))
        assertTrue(items[1].isComplete(130))
        assertEquals(30L, items[2].doneOf(130))
        assertEquals(0.6f, items[2].fractionOf(130), 0.0001f)
        assertFalse(items[2].isComplete(130))
        assertEquals(0L, items[3].doneOf(130))
        assertEquals(2, BatchPlan.completedCount(items, 130))   // photo and the empty file; clip.mp4 is the one moving

        // an empty file counts as in once the batch reaches it, and is never "in" before that
        assertEquals(0, BatchPlan.completedCount(items, 99))
        assertEquals(2, BatchPlan.completedCount(items, 100))
        assertEquals(5, BatchPlan.completedCount(items, 600))
        assertEquals(1f, items[1].fractionOf(100), 0.0f)
        assertEquals(0f, items[1].fractionOf(99), 0.0f)
    }

    @Test
    fun an_empty_plan_is_harmless() {
        assertTrue(BatchPlan.items(emptyList()).isEmpty())
        assertEquals(0L, BatchPlan.totalBytes(emptyList()))
        assertEquals(0, BatchPlan.completedCount(emptyList(), 10))
    }

    // ------------------------------------------------------------------ against real transfers

    private class Recorder : TransferListener {
        @Volatile var plan: List<GroupOffer>? = null
        @Volatile var plans = 0
        /** groupId, fileIndex, done, total */
        val progress = CopyOnWriteArrayList<LongArray>()

        override fun onPlan(groups: List<GroupOffer>) {
            plan = groups
            plans++
        }

        override fun onProgress(groupId: Int, fileIndex: Int, doneBytes: Long, totalBytes: Long) {
            progress.add(longArrayOf(groupId.toLong(), fileIndex.toLong(), doneBytes, totalBytes))
        }
    }

    /** Every progress call the receiver made must agree with the lines worked out from the plan. */
    private fun assertLinesFollowTheTransfer(rec: Recorder) {
        assertNotNull(rec.plan)
        val items = BatchPlan.items(rec.plan!!)
        assertTrue(rec.progress.isNotEmpty())
        var lastDone = -1L
        var lastCompleted = 0
        for (p in rec.progress) {
            val group = p[0].toInt()
            val file = p[1].toInt()
            val done = p[2]
            assertEquals("the batch total", BatchPlan.totalBytes(items), p[3])
            val item = items.first { it.groupId == group && (it.fileIndex == file || it.fileIndex == -1) }
            val index = items.indexOf(item)

            assertTrue("done $done must sit inside its line ${item.start}..${item.end}", done >= item.start && done <= item.end)
            assertTrue("progress never goes back", done >= lastDone)
            lastDone = done
            // everything before the line moving now is in, and nothing after it is (but empty files)
            assertTrue(items.take(index).all { it.isComplete(done) })
            assertTrue(items.drop(index + 1).filter { it.size > 0 }.none { it.isComplete(done) })
            val completed = BatchPlan.completedCount(items, done)
            assertTrue("completed count never goes back", completed >= lastCompleted)
            lastCompleted = completed
            assertTrue(completed >= index)
        }
        val total = BatchPlan.totalBytes(items)
        assertEquals(total, lastDone)
        assertTrue(items.all { it.isComplete(total) })
        assertEquals(items.size, BatchPlan.completedCount(items, total))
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

        // nothing cancelled: the live numbers are the plain ones
        val plain = BatchPlan.live(items, 250)
        assertEquals(750L, plain.totalBytes)
        assertEquals(250L, plain.doneBytes)
        assertEquals(1, plain.finished)
        assertEquals(4, plain.count)

        // b.bin (the file moving now, 150 of 300 in) is cancelled: it is not part of the work any more
        val cancelled = BatchPlan.withCancelled(items, 1, 1)
        assertTrue(cancelled[1].cancelled)
        assertFalse(cancelled[0].cancelled)
        val moving = BatchPlan.live(cancelled, 250)
        assertEquals(450L, moving.totalBytes)
        assertEquals(100L, moving.doneBytes)   // only a.bin
        assertEquals(1, moving.finished)
        assertEquals(3, moving.count)
        // the batch's byte count reaches its end all the same, so every line that is left ends complete
        val end = BatchPlan.live(cancelled, 750)
        assertEquals(450L, end.totalBytes)
        assertEquals(450L, end.doneBytes)
        assertEquals(3, end.finished)
        assertEquals(1f, end.fraction, 0f)

        // a group is one line: cancelling any of its files marks it, and nothing else
        val game = BatchPlan.withCancelled(items, 2, 1)
        assertTrue(game[3].cancelled)
        assertEquals(3, game.count { !it.cancelled })
        // asking again, or about a file that is not there, changes nothing (the same list comes back)
        assertTrue(BatchPlan.withCancelled(cancelled, 1, 1) === cancelled)
        assertTrue(BatchPlan.withCancelled(items, 7, 0) === items)

        // marking and un-marking by key; the layout is the same whatever was cancelled
        val back = BatchPlan.withCancelledKey(cancelled, items[1].key, false)
        assertEquals(items, back)
        assertTrue(BatchPlan.sameLayout(items, cancelled))
        assertFalse(BatchPlan.sameLayout(items, items.dropLast(1)))
        // everything cancelled: nothing is left to do, and the fraction is a plain 0 (no division by zero)
        val none = BatchPlan.live(items.map { it.copy(cancelled = true) }, 400)
        assertEquals(0L, none.totalBytes)
        assertEquals(0f, none.fraction, 0f)
    }
}
