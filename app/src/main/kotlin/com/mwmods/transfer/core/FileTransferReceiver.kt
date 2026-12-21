// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.core

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.zip.CRC32

/**
 * Usage (from a background thread / foreground service):
 *
 *   val link = SessionLink.parse(scannedQrText) ?: return
 *   val receiver = FileTransferReceiver(link, resolver, chooser = { offers -> ids the user ticked }, listener)
 *   val result = receiver.receive()
 *
 * [chooser] is the hook for the "what do you want to receive?" screen. It runs on the calling
 * thread and may block while the user decides (up to Protocol.USER_DECISION_TIMEOUT_MS).
 *
 * When a transfer breaks, what arrived is kept (see FileSink / ResumeLedger) and the next attempt continues from there.
 */
class FileTransferReceiver(
    private val link: SessionLink,
    private val resolver: DestinationResolver,
    private val chooser: (List<GroupOffer>) -> Collection<Int> = { offers -> offers.map { it.id } },
    private val listener: TransferListener? = null,
    /** How many files this phone allows to be written at once (the sender's own number can lower it); 1 = one after the other. */
    private val parallelFiles: Int = 1
) : RoundControl {
    @Volatile private var cancelled = false
    @Volatile private var socket: Socket? = null
    @Volatile private var book: CancelBook? = null
    private val pauses = PauseBook()

    /** The most files that were open at the same moment (the tests look at it). */
    @Volatile internal var peakOpen = 0

    fun cancel() {
        cancelled = true
        runCatching { socket?.close() }
    }

    fun receive(connectTimeoutMs: Int = 10_000): TransferResult {
        val sock = Socket()
        socket = sock
        return sock.use { s ->
            s.tcpNoDelay = true
            s.receiveBufferSize = Protocol.SOCKET_BUFFER
            s.soTimeout = Protocol.IO_TIMEOUT_MS
            s.connect(InetSocketAddress(link.host, link.port), connectTimeoutMs)
            session(s)
        }
    }

    private fun session(sock: Socket): TransferResult {
        // The same buffered stream serves the plaintext handshake and the encrypted records afterwards.
        val rawIn = BufferedInputStream(sock.getInputStream(), Protocol.BUFFER_SIZE)

        // Key exchange + proof that we know the QR code. A wrong code surfaces as HandshakeException.
        val channel = Handshake.asClient(rawIn, sock.getOutputStream(), link.token)
        return collect(sock, channel)
    }

    /** What this receiver holds of one file from an earlier attempt. */
    private sealed class Held {
        /** The file is complete (and verified); [crc] is the CRC32 of all of it. */
        class Complete(val crc: Int) : Held()

        /** [length] bytes of it are there; [crc] has already been fed with them, so it can carry on. */
        class Partial(val length: Long, val crc: CRC32) : Held()
    }

    override fun cancelFile(groupId: Int, fileIndex: Int): Boolean? {
        val b = book ?: return null
        return when (b.request(slotOf(groupId, fileIndex))) {
            CancelBook.Request.NEW -> {
                listener?.onFileCancelled(groupId, fileIndex)
                pauses.nudge()
                true
            }
            CancelBook.Request.ALREADY -> true
            else -> false
        }
    }

    /**
     * The tap shows at once; the sender (which holds the stream) is asked, and answers with the state it ended up in, which
     * is what this phone then shows.
     */
    override fun pauseFile(groupId: Int, fileIndex: Int, paused: Boolean): Boolean? {
        val b = book ?: return null
        if (paused && !b.isOpen(groupId, fileIndex)) return false
        if (pauses.set(slotOf(groupId, fileIndex), paused)) listener?.onFilePaused(groupId, fileIndex, paused)
        return true
    }

    /** The sender says a line is paused / resumed there (the state that counts: it holds the stream). */
    private fun learnPause(groupId: Int, fileIndex: Int, paused: Boolean) {
        if (pauses.learned(slotOf(groupId, fileIndex), paused, echo = false)) listener?.onFilePaused(groupId, fileIndex, paused)
    }

    /** The sender says a file was cancelled there: nothing of it is wanted any more. */
    private fun learn(slot: Long) {
        val b = book ?: return
        if (b.learned(slot)) listener?.onFileCancelled(groupOfSlot(slot), fileOfSlot(slot))
    }

    /** Tells the sender about files cancelled, paused or resumed here since the last time. */
    private fun tell(output: DataOutputStream) {
        val slots = book?.takeUntold().orEmpty()
        val changes = pauses.takeUntold()
        if (slots.isEmpty() && changes.isEmpty()) return
        for (slot in slots) output.writeCancelMessage(groupOfSlot(slot), fileOfSlot(slot))
        for (change in changes) output.writePauseMessage(groupOfSlot(change.slot), fileOfSlot(change.slot), change.paused)
        output.flush()
    }

    /**
     * Waits until the sender has said something, in small steps, so that what the user does here meanwhile (a cancel, a
     * pause, a resume) reaches the sender at once instead of with its next frame, which may be seconds away when
     * everything is paused. Gives up after the time a read may wait in any case.
     */
    private fun awaitIncoming(sock: Socket, channel: SecureStreams, failure: AtomicReference<Throwable?>) {
        val limitNs = sock.soTimeout.toLong().let { if (it <= 0L) Long.MAX_VALUE else it * 1_000_000L }
        val since = System.nanoTime()
        while (true) {
            if (cancelled) throw IOException("Cancelled")
            failure.get()?.let { throw it }
            tell(channel.output)
            // waits at most a moment, and ends at once when the connection is closed (a read then fails with the reason)
            if (channel.awaitIncoming(sock, IDLE_TICK_MS.toInt())) return
            if (System.nanoTime() - since > limitNs) throw SocketTimeoutException("The other phone went silent")
        }
    }

    private companion object {
        /** How often a quiet connection is looked at for what the user did here. */
        const val IDLE_TICK_MS = 50L

        /** A sender that has this many files begun and not ended is not one of ours. */
        const val MAX_OPEN = 256
    }

    /** One file while it is being received: its frames are handled one after the other, by whichever thread is free. */
    private class FileCtx(val group: GroupOffer, val index: Int, val sink: FileSink, val hold: Held?) {
        val file: FileEntry = group.files[index]
        val slot: Long = slotOf(group.id, index)

        // ---- only the reading thread
        var inbound = 0L          // bytes of it that are still to come
        var lastFrame = false     // its END or ABORT has been read

        // ---- only the task that runs for it
        var crc: CRC32? = null    // null: it is complete here already, nothing is written
        var out: OutputStream? = null
        var counted = 0L          // how much of it the bars have passed
        var dropped = false       // cancelled here: what comes is read and thrown away
        var opened = false

        // ---- the queue
        val tasks = java.util.ArrayDeque<() -> Unit>()
        var scheduled = false
    }

    /**
     * The receiving half, over an already authenticated channel. Used directly by two-way sessions
     * (Session.kt), where either phone can be the one that receives a batch.
     *
     * This thread reads the frames and hands each file's work (open, write, check, keep) to a small pool of threads, so the
     * files that move together are written together.
     */
    internal fun collect(sock: Socket, channel: SecureStreams): TransferResult {
        val input = channel.input
        val output = channel.output
        listener?.onConnected()

        val offers = input.readOffer()
        if (!offers.all { it.isWellFormed() }) throw NonRetryableException("Malformed offer (unsafe path or package name)")

        // Resolve destinations BEFORE accepting: a group we cannot write to is simply not accepted.
        val wanted = chooser(offers).toSet()
        val sinks = LinkedHashMap<Int, FileSink>()
        for (group in offers) {
            if (group.id in wanted) {
                resolver.sinkFor(group)?.let { sinks[group.id] = LockedSink(it) }   // files write at once: one call on a sink at a time
            }
        }
        val lanes = parallelFiles.coerceIn(1, Protocol.MAX_PARALLEL)
        output.writeAccept(sinks.keys, lanes)
        if (sinks.isEmpty()) return TransferResult(emptySet(), emptyList())

        val chosen = offers.filter { it.id in sinks }
        val book = CancelBook(chosen)
        this.book = book
        listener?.onPlan(chosen)   // the screen lists the files now, before what an earlier attempt left is checked
        val ledger = resolver.ledger()
        val buf = ByteArray(Protocol.BUFFER_SIZE)

        // What an earlier attempt left of these files: complete ones are skipped, a half-written one is continued.
        val held = HashMap<Long, Held>()
        val resume = ArrayList<ResumeEntry>()
        for (group in chosen) {
            val sink = sinks.getValue(group.id)
            for ((index, file) in group.files.withIndex()) {
                if (cancelled) throw IOException("Cancelled")
                if (book.isCancelled(slotOf(group.id, index))) {
                    // the user already dropped this file (before a break, say): the sender is told not to send it
                    resume.add(ResumeEntry(group.id, index, Protocol.RESUME_CANCELLED, 0))
                    continue
                }
                val key = ResumeKeys.fileKey(group, file)
                val done = ledger.done(key)
                if (done != null) {
                    if (sink.hasComplete(done.location, file.size)) {
                        held[slotOf(group.id, index)] = Held.Complete(done.crc)
                        resume.add(ResumeEntry(group.id, index, file.size, done.crc))
                        continue
                    }
                    ledger.forget(key)   // the file is gone (deleted, or the folder was cleaned)
                }
                val length = try {
                    sink.partialLength(file.relPath, file.size)
                } catch (e: Exception) {
                    0L
                }
                if (length > 0) {
                    val crc = CRC32()
                    val intact = try {
                        sink.readPartial(file.relPath).use { readIntoCrc(it, length, crc, buf) }
                    } catch (e: Exception) {
                        false
                    }
                    if (intact) {
                        held[slotOf(group.id, index)] = Held.Partial(length, crc)
                        resume.add(ResumeEntry(group.id, index, length, crc.value.toInt()))
                    } else {
                        runCatching { sink.discard(file.relPath) }   // unreadable: start this file over
                    }
                }
            }
        }
        output.writeResume(resume)
        // The sender may need a while to check what we hold (it reads the same bytes of its own file): until its first
        // file begins, a quiet connection is allowed to stay quiet for longer.
        if (held.isNotEmpty()) sock.soTimeout = Protocol.RESUME_TIMEOUT_MS

        val totalFiles = chosen.sumOf { it.files.size }
        val intake = Intake(sock, channel, chosen, sinks, held, ledger, book, Progress(chosen, listener), lanes)
        return intake.run(totalFiles)
    }

    /** Everything one round of receiving needs while the frames come in. */
    private inner class Intake(
        val sock: Socket,
        val channel: SecureStreams,
        val chosen: List<GroupOffer>,
        val sinks: Map<Int, FileSink>,
        val held: Map<Long, Held>,
        val ledger: ResumeLedger,
        val book: CancelBook,
        val progress: Progress,
        val lanes: Int
    ) {
        private val input = channel.input
        private val output = channel.output
        private val groupById = chosen.associateBy { it.id }

        private val failure = AtomicReference<Throwable?>(null)
        private val failed = java.util.Collections.synchronizedList(ArrayList<FailedFile>())
        private val ledgerLock = Any()

        /** Files begun here and not through yet (the end task takes them out). */
        private val live = ConcurrentHashMap<Long, FileCtx>()
        private val seen = HashSet<Long>()   // reading thread: every file the sender has begun (or skipped)

        private val pool = Executors.newFixedThreadPool(lanes) { r -> Thread(r, "transfer-receive").also { it.isDaemon = true } }
        private val outstanding = AtomicInteger(0)
        private val idle = Object()

        // What has been read but not yet written is limited, so a slow disk slows the sender down instead of filling memory.
        private val budget = Semaphore(lanes * 4 + 4)
        private val spare = ConcurrentLinkedQueue<ByteArray>()

        private fun fail(e: Throwable) {
            if (failure.compareAndSet(null, e)) runCatching { sock.close() }   // wakes the reading thread
        }

        /** Queues [task] for [ctx]; the tasks of one file run in order, one at a time, on whichever pool thread is free. */
        private fun post(ctx: FileCtx, task: () -> Unit) {
            outstanding.incrementAndGet()
            synchronized(ctx) {
                ctx.tasks.add(task)
                if (ctx.scheduled) return
                ctx.scheduled = true
            }
            pool.execute { drain(ctx) }
        }

        private fun drain(ctx: FileCtx) {
            while (true) {
                val task = synchronized(ctx) {
                    val next = ctx.tasks.poll()
                    if (next == null) ctx.scheduled = false
                    next
                } ?: return
                try {
                    if (failure.get() == null) task()
                } catch (e: Throwable) {
                    fail(e)
                } finally {
                    if (outstanding.decrementAndGet() == 0) synchronized(idle) { idle.notifyAll() }
                }
            }
        }

        private fun awaitTasks() {
            synchronized(idle) {
                while (outstanding.get() > 0 && failure.get() == null) idle.wait(100)
            }
        }

        fun run(totalFiles: Int): TransferResult {
            try {
                var firstFrame = true
                while (true) {
                    awaitIncoming(sock, channel, failure)
                    when (val tag = input.readUnsignedByte()) {
                        Protocol.FRAME_BEGIN -> {
                            if (firstFrame) sock.soTimeout = Protocol.IO_TIMEOUT_MS
                            firstFrame = false
                            begin()
                        }
                        Protocol.FRAME_DATA -> data()
                        Protocol.FRAME_END -> end()
                        Protocol.FRAME_ABORT -> abort()
                        Protocol.FRAME_BEAT -> Unit   // the sender holds everything and is still there
                        Protocol.FRAME_CANCELLED -> learn(slotOf(input.readInt(), input.readInt()))
                        Protocol.FRAME_PAUSED -> pausedNotice(true)
                        Protocol.FRAME_RESUMED -> pausedNotice(false)
                        Protocol.FRAME_DONE -> {
                            if (input.readInt() != Protocol.END_MARKER) throw IOException("Missing end marker")
                            break
                        }
                        else -> throw NonRetryableException("Bad frame $tag")
                    }
                }
                sock.soTimeout = Protocol.IO_TIMEOUT_MS
                awaitTasks()
                failure.get()?.let { throw it }
                if (live.isNotEmpty() || seen.size != totalFiles) throw NonRetryableException("The sender ended before every file did")

                chosen.lastOrNull { it.files.isNotEmpty() }?.let { progress.finish(it.id, it.files.lastIndex) }
            } catch (e: Throwable) {
                val cause = failure.get() ?: e
                pool.shutdownNow()
                runCatching { pool.awaitTermination(10, TimeUnit.SECONDS) }
                // A cut connection keeps what arrived, so the next attempt continues from here. A cancel does not.
                for (ctx in live.values) {
                    runCatching { ctx.out?.close() }
                    if (ctx.opened && !ctx.dropped) {
                        if (cancelled) runCatching { ctx.sink.discard(ctx.file.relPath) } else runCatching { ctx.sink.suspend(ctx.file.relPath) }
                    }
                }
                runCatching { ledger.flush() }
                throw cause
            }
            pool.shutdown()

            val answered = try {
                tell(output)
                output.writeByte(Protocol.MSG_FAILURES)
                output.writeFailures(synchronized(failed) { ArrayList(failed) })
                true
            } catch (e: IOException) {
                false   // everything is here; the sender will learn it when it retries (every file is skipped then)
            }
            if (answered && failed.isEmpty()) {
                // the batch is over: nothing is left to resume
                for (group in chosen) for (file in group.files) synchronized(ledgerLock) { ledger.forget(ResumeKeys.fileKey(group, file)) }
            }
            runCatching { ledger.flush() }
            return TransferResult(sinks.keys.toSet(), synchronized(failed) { ArrayList(failed) })
        }

        private fun pausedNotice(paused: Boolean) {
            val groupId = input.readInt()
            val fileIndex = input.readInt()
            learnPause(groupId, fileIndex, paused)
        }

        private fun begin() {
            val groupId = input.readInt()
            val fileIndex = input.readInt()
            val start = input.readLong()
            val group = groupById[groupId] ?: throw NonRetryableException("Frame for an unknown group $groupId")
            if (fileIndex !in group.files.indices) throw NonRetryableException("Frame for an unknown file $groupId/$fileIndex")
            val slot = slotOf(groupId, fileIndex)
            if (!seen.add(slot)) throw NonRetryableException("File begun twice: ${group.files[fileIndex].relPath}")
            val ctx = FileCtx(group, fileIndex, sinks.getValue(groupId), held[slot])
            val file = ctx.file

            if (start == Protocol.START_SKIPPED) {
                // this file is not coming: it was cancelled before it began (on either phone)
                post(ctx) {
                    learn(slot)
                    runCatching { ctx.sink.discard(file.relPath) }   // what an earlier attempt left of it is not wanted either
                    progress.skip(groupId, fileIndex, file.size)
                    book.finish(slot)
                }
                return
            }

            // crc == null: the file is already complete here, nothing will be written
            val hold = ctx.hold
            val crc: CRC32? = when {
                hold is Held.Complete && start == file.size -> null
                hold is Held.Partial && start == hold.length -> hold.crc
                start == 0L -> CRC32()   // the sender did not accept what we hold (or we hold nothing): from the start
                else -> throw NonRetryableException("Unexpected start offset $start for ${file.relPath}")
            }
            if (live.size >= MAX_OPEN) throw NonRetryableException("Too many files at once")
            ctx.inbound = file.size - start
            live[slot] = ctx
            if (live.size > peakOpen) peakOpen = live.size
            post(ctx) {
                ctx.crc = crc
                progress.skip(groupId, fileIndex, start)
                ctx.counted = start
                // Cancelled here while the sender was already on its way: what it sends of this file is read and thrown away.
                ctx.dropped = book.isCancelled(slot)
                if (ctx.dropped) {
                    runCatching { ctx.sink.discard(file.relPath) }
                } else if (crc != null) {
                    ctx.out = try {
                        if (start > 0) ctx.sink.openResume(file.relPath, start) else ctx.sink.open(file.relPath)
                    } catch (e: Throwable) {
                        runCatching { ctx.sink.discard(file.relPath) }   // never loop on a partial file that cannot be opened
                        throw e
                    }
                    ctx.opened = true
                }
            }
        }

        private fun data() {
            val groupId = input.readInt()
            val fileIndex = input.readInt()
            val n = input.readInt()
            val ctx = live[slotOf(groupId, fileIndex)]
            if (ctx == null || ctx.lastFrame) throw NonRetryableException("Data for a file that is not moving: $groupId/$fileIndex")
            if (n <= 0 || n > Protocol.BUFFER_SIZE) throw NonRetryableException("Bad chunk length $n")
            if (n > ctx.inbound) throw NonRetryableException("More data than the file has: ${ctx.file.relPath}")
            ctx.inbound -= n

            // a place in the queue of what is to be written (the user may cancel or pause meanwhile: that is sent on the way)
            while (!budget.tryAcquire(IDLE_TICK_MS, TimeUnit.MILLISECONDS)) {
                if (cancelled) throw IOException("Cancelled")
                failure.get()?.let { throw it }
                tell(output)
            }
            val chunk = spare.poll() ?: ByteArray(Protocol.BUFFER_SIZE)
            try {
                input.readFully(chunk, 0, n)
            } catch (e: Throwable) {
                budget.release()
                throw e
            }
            post(ctx) {
                try {
                    if (!ctx.dropped && book.isCancelled(ctx.slot)) {
                        ctx.dropped = true
                        runCatching { ctx.out?.close() }
                        ctx.out = null
                        runCatching { ctx.sink.discard(ctx.file.relPath) }
                    }
                    ctx.out?.write(chunk, 0, n)
                    ctx.crc?.update(chunk, 0, n)
                    ctx.counted += n
                    progress.add(groupId, fileIndex, n)
                } finally {
                    spare.add(chunk)
                    budget.release()
                }
            }
        }

        private fun end() {
            val groupId = input.readInt()
            val fileIndex = input.readInt()
            val expected = input.readInt()
            val ctx = live[slotOf(groupId, fileIndex)]
            if (ctx == null || ctx.lastFrame) throw NonRetryableException("End of a file that is not moving: $groupId/$fileIndex")
            if (ctx.inbound != 0L) throw NonRetryableException("The sender ended ${ctx.file.relPath} early")
            ctx.lastFrame = true
            post(ctx) {
                val file = ctx.file
                val slot = ctx.slot
                ctx.out?.close()
                ctx.out = null
                if (ctx.dropped) {
                    book.finish(slot)   // cancelled here: all of it came, none of it is kept
                } else if (!book.freeze(slot)) {
                    // cancelled in the very last moment: not committed
                    if (ctx.opened) runCatching { ctx.sink.discard(file.relPath) }
                } else {
                    val crc = ctx.crc
                    val actual = crc?.value?.toInt() ?: (ctx.hold as Held.Complete).crc
                    val key = ResumeKeys.fileKey(ctx.group, file)
                    if (expected != actual) {
                        if (crc != null) ctx.sink.discard(file.relPath)
                        synchronized(ledgerLock) { ledger.forget(key) }
                        failed.add(FailedFile(groupId, fileIndex))
                    } else {
                        if (crc != null) {
                            val where = ctx.sink.commit(file.relPath)
                            synchronized(ledgerLock) { ledger.markDone(key, actual, where) }
                        }
                        listener?.onFileDone(groupId, fileIndex)
                    }
                }
                progress.skip(groupId, fileIndex, 0)   // a file with no bytes shows on the list once it is through
                live.remove(slot)
            }
        }

        private fun abort() {
            val groupId = input.readInt()
            val fileIndex = input.readInt()
            val ctx = live[slotOf(groupId, fileIndex)]
            if (ctx == null || ctx.lastFrame) throw NonRetryableException("Abort of a file that is not moving: $groupId/$fileIndex")
            ctx.lastFrame = true
            post(ctx) {
                // the sender stopped this file half way (the user cancelled it there): no CRC follows
                ctx.out?.close()
                ctx.out = null
                learn(ctx.slot)
                if (ctx.opened && !ctx.dropped) runCatching { ctx.sink.discard(ctx.file.relPath) }
                progress.skip(groupId, fileIndex, ctx.file.size - ctx.counted)
                book.finish(ctx.slot)
                live.remove(ctx.slot)
            }
        }
    }
}
