// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.core

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import java.util.zip.CRC32
import kotlin.concurrent.withLock

/**
 * Usage (always from a background thread / foreground service):
 *
 *   val sender = FileTransferSender(token, groups, listener)
 *   val port = sender.start()              // then show SessionLink(ip, port, token).toUri() as a QR code
 *   val result = sender.serveOnce()        // blocks until the receiver finished
 */
class FileTransferSender(
    private val token: String,
    private val groups: List<SendGroup>,
    private val listener: TransferListener? = null,
    private val stallTimeoutMs: Long = Protocol.STALL_TIMEOUT_MS,
    private val holdBeatMs: Long = Protocol.HOLD_BEAT_MS,
    /** How many files this phone is willing to send at once. The receiver's own number can lower it; 1 = one after the other. */
    private val parallelFiles: Int = 1
) : RoundControl {
    @Volatile private var cancelled = false
    @Volatile private var book: CancelBook? = null
    private val pauses = PauseBook()

    /** How many "still here" beats went out while nothing else was written (the tests look at it). */
    @Volatile internal var beatsSent = 0

    /** The most files that were being sent at the same moment (the tests look at it). */
    @Volatile internal var peakRunning = 0
    @Volatile private var server: ServerSocket? = null
    @Volatile private var client: Socket? = null

    /** Binds the server socket. port = 0 picks a free port. Returns the port actually used. */
    fun start(port: Int = 0): Int {
        val s = ServerSocket()
        s.reuseAddress = true
        s.receiveBufferSize = Protocol.SOCKET_BUFFER
        s.bind(InetSocketAddress(port))
        server = s
        return s.localPort
    }

    fun cancel() {
        cancelled = true
        runCatching { client?.close() }
        runCatching { server?.close() }
    }

    /**
     * Waits for ONE authenticated receiver and runs the whole transfer.
     * Wrong-code / stray connections are dropped and the sender keeps waiting.
     */
    fun serveOnce(waitForReceiverMs: Int = 5 * 60_000): TransferResult {
        val srv = server ?: error("Call start() first")
        srv.soTimeout = waitForReceiverMs
        var result: TransferResult? = null
        try {
            while (result == null) {
                if (cancelled) throw IOException("Cancelled")
                val sock = srv.accept()
                client = sock
                try {
                    result = sock.use { runSession(it) }
                } catch (e: HandshakeException) {
                    // wrong code or not our protocol: ignore and keep waiting for the real receiver
                } finally {
                    client = null
                }
            }
        } finally {
            runCatching { srv.close() }
        }
        return checkNotNull(result)
    }

    private fun runSession(sock: Socket): TransferResult {
        sock.tcpNoDelay = true
        sock.sendBufferSize = Protocol.SOCKET_BUFFER
        sock.soTimeout = Protocol.HANDSHAKE_TIMEOUT_MS
        // The same buffered stream serves the plaintext handshake and the encrypted records afterwards.
        val rawIn = BufferedInputStream(sock.getInputStream(), Protocol.BUFFER_SIZE)

        // Key exchange + proof that the receiver knows the QR code. Throws HandshakeException otherwise.
        val channel = Handshake.asServer(rawIn, sock.getOutputStream(), token)
        return transmit(sock, channel)
    }

    /** Closes the connection when nothing has moved for [stallMs]: a write to a dead connection can block for many minutes. */
    private class Watchdog(private val sock: Socket, private val stallMs: Long) : Thread("transfer-watchdog") {
        @Volatile private var lastNs = System.nanoTime()
        @Volatile private var stopped = false

        init {
            isDaemon = true
        }

        fun ping() {
            lastNs = System.nanoTime()
        }

        fun finish() {
            stopped = true
            interrupt()
        }

        override fun run() {
            val tick = minOf(1_000L, maxOf(10L, stallMs / 4))
            while (!stopped) {
                try {
                    sleep(tick)
                } catch (e: InterruptedException) {
                    return
                }
                if (!stopped && (System.nanoTime() - lastNs) / 1_000_000L > stallMs) {
                    runCatching { sock.close() }
                    return
                }
            }
        }
    }

    override fun cancelFile(groupId: Int, fileIndex: Int): Boolean? {
        val b = book ?: return null
        return when (b.request(slotOf(groupId, fileIndex))) {
            CancelBook.Request.NEW -> {
                listener?.onFileCancelled(groupId, fileIndex)
                pauses.nudge()   // a paused file that is cancelled must not keep waiting
                true
            }
            CancelBook.Request.ALREADY -> true
            else -> false
        }
    }

    override fun pauseFile(groupId: Int, fileIndex: Int, paused: Boolean): Boolean? {
        val b = book ?: return null
        if (paused && !b.isOpen(groupId, fileIndex)) return false
        if (pauses.set(slotOf(groupId, fileIndex), paused)) listener?.onFilePaused(groupId, fileIndex, paused)
        return true
    }

    /** The receiver asks to pause / resume a line. The sender holds the files, so it decides, and answers with the state it ended up in. */
    private fun learnPause(groupId: Int, fileIndex: Int, paused: Boolean) {
        val b = book ?: return
        val slot = slotOf(groupId, fileIndex)
        if (paused && !b.isOpen(groupId, fileIndex)) {
            pauses.say(slot, false)   // too late, it ended: the receiver's screen must not keep a pause that holds nothing
            return
        }
        if (pauses.learned(slot, paused, echo = true)) listener?.onFilePaused(groupId, fileIndex, paused)
    }

    /** The receiver cancelled a file: it is dropped when its turn comes (or at once when it is moving). */
    private fun learn(slot: Long) {
        val b = book ?: return
        if (b.learned(slot)) listener?.onFileCancelled(groupOfSlot(slot), fileOfSlot(slot))
    }

    /** Takes in what the receiver said meanwhile; never waits. Only the control loop reads (see [transmit]). */
    private fun listen(channel: SecureStreams) {
        while (channel.hasIncoming()) {
            when (val type = channel.input.readUnsignedByte()) {
                Protocol.MSG_CANCEL -> learn(slotOf(channel.input.readInt(), channel.input.readInt()))
                Protocol.MSG_PAUSE, Protocol.MSG_RESUME -> {
                    val groupId = channel.input.readInt()
                    val fileIndex = channel.input.readInt()
                    learnPause(groupId, fileIndex, type == Protocol.MSG_PAUSE)
                }
                else -> throw IOException("Unexpected message from the receiver: $type")
            }
        }
    }

    /** One file of the batch while it is being sent. A paused file keeps all of this and waits in the scheduler. */
    private class Job(val group: SendGroup, val index: Int, val source: FileSource, val held: ResumeEntry?) {
        val groupId: Int get() = group.id
        val slot: Long = slotOf(group.id, index)
        var stream: InputStream? = null
        var crc = CRC32()
        var start = 0L
        var remaining = 0L

        /** The stream is open and, when the receiver held a part of the file, that part has been checked. */
        var prepared = false

        /** The receiver has been told this file begins. */
        var begun = false

        fun close() {
            runCatching { stream?.close() }
            stream = null
        }
    }

    /**
     * Hands the files to the workers: in the order of the batch, except that a paused file that has not begun is passed
     * over (it must not hold the others) and a paused file that is half sent waits here with its place kept.
     */
    private inner class Scheduler(jobs: List<Job>) {
        private val lock = Object()
        private val pending = java.util.LinkedList<Job>(jobs)
        private val parked = ArrayList<Job>()
        private var running = 0
        val all: List<Job> = jobs

        private fun eligible(job: Job): Boolean =
            book?.isCancelled(job.slot) == true || !pauses.isPaused(job.groupId, job.index)

        /** The next file a worker can work on, or null (nothing can move right now, or everything has ended: see [finished]). */
        fun take(): Job? = synchronized(lock) {
            var found: Job? = null
            val parkedIt = parked.iterator()
            while (parkedIt.hasNext()) {
                val job = parkedIt.next()
                if (eligible(job)) {
                    parkedIt.remove()
                    found = job
                    break
                }
            }
            if (found == null) {
                val it = pending.iterator()
                while (it.hasNext()) {
                    val job = it.next()
                    if (eligible(job)) {
                        it.remove()
                        found = job
                        break
                    }
                }
            }
            if (found != null) {
                running++
                if (running > peakRunning) peakRunning = running
            }
            found
        }

        /** The worker is through with [job]: [paused] = it stopped half way and waits for a resume. */
        fun release(job: Job, paused: Boolean) = synchronized(lock) {
            running--
            if (paused) {
                if (job.begun) parked.add(job) else pending.addFirst(job)   // not begun: back to the front, it goes first after its resume
            }
        }

        /** Every file has ended: nothing waits and nobody is working. */
        fun finished(): Boolean = synchronized(lock) { pending.isEmpty() && parked.isEmpty() && running == 0 }

        fun closeAll() {
            for (job in all) job.close()
        }
    }

    /** Whoever writes to the connection holds this; every frame is written whole. */
    private class Wire(val output: DataOutputStream, val watchdog: Watchdog) {
        val lock = ReentrantLock(true)
        var lastWriteNs = System.nanoTime()
        var dirty = false

        inline fun frame(block: DataOutputStream.() -> Unit) {
            lock.withLock {
                output.block()
                dirty = true
                lastWriteNs = System.nanoTime()
            }
            watchdog.ping()
        }
    }

    /** Looks after the connection while the workers send: what the receiver said, what was cancelled or paused here, "still here" beats, and flushing. */
    private fun tick(channel: SecureStreams, wire: Wire) {
        listen(channel)
        val b = book
        wire.lock.withLock {
            val output = wire.output
            if (b != null) {
                for (slot in b.takeUntold()) {
                    output.writeByte(Protocol.FRAME_CANCELLED)
                    output.writeInt(groupOfSlot(slot))
                    output.writeInt(fileOfSlot(slot))
                    wire.dirty = true
                }
            }
            for (change in pauses.takeUntold()) {
                output.writeByte(if (change.paused) Protocol.FRAME_PAUSED else Protocol.FRAME_RESUMED)
                output.writeInt(groupOfSlot(change.slot))
                output.writeInt(fileOfSlot(change.slot))
                wire.dirty = true
            }
            val now = System.nanoTime()
            if (now - wire.lastWriteNs >= holdBeatMs * 1_000_000L) {
                output.writeByte(Protocol.FRAME_BEAT)
                beatsSent++
                wire.dirty = true
                wire.lastWriteNs = now
            }
            if (wire.dirty) {
                output.flush()   // what is still in the encrypted buffer (the end of the last chunk) must reach the receiver now
                wire.dirty = false
                wire.watchdog.ping()
            }
        }
    }

    /**
     * The transfer itself, over an already authenticated channel. Used directly by two-way sessions
     * (Session.kt), where either phone can be the one that sends a batch.
     *
     * Up to [parallelFiles] (or what the receiver allows, if less) worker threads send files at the same time over the one
     * connection. This thread looks after the connection meanwhile (see [tick]) and is the only one that reads from it.
     */
    internal fun transmit(sock: Socket, channel: SecureStreams): TransferResult {
        val input = channel.input
        val output = channel.output
        listener?.onConnected()

        val offers = groups.map { it.offer }
        output.writeOffer(offers)

        // The receiver may be showing a "what do you want to receive?" screen.
        sock.soTimeout = Protocol.USER_DECISION_TIMEOUT_MS
        val answer = input.readAccept(offers)
        val accepted = answer.ids
        if (accepted.isEmpty()) return TransferResult(emptySet(), emptyList())
        val lanes = minOf(parallelFiles.coerceIn(1, Protocol.MAX_PARALLEL), answer.parallel)

        val chosen = groups.filter { it.id in accepted }
        val totalFiles = chosen.sumOf { it.sources.size }
        val book = CancelBook(chosen.map { it.offer })
        this.book = book
        listener?.onPlan(chosen.map { it.offer })   // the screen lists the files now

        // What the receiver already holds of these files (it may take a while to read a big half-written file).
        sock.soTimeout = Protocol.RESUME_TIMEOUT_MS
        val resume = HashMap<Long, ResumeEntry>()
        for (entry in input.readResume(totalFiles)) {
            val slot = slotOf(entry.groupId, entry.fileIndex)
            if (entry.offset == Protocol.RESUME_CANCELLED) learn(slot) else resume[slot] = entry
        }
        sock.soTimeout = Protocol.USER_DECISION_TIMEOUT_MS

        val progress = Progress(chosen.map { it.offer }, listener)
        val jobs = ArrayList<Job>(totalFiles)
        for (group in chosen) {
            for ((index, source) in group.sources.withIndex()) jobs.add(Job(group, index, source, resume[slotOf(group.id, index)]))
        }
        val scheduler = Scheduler(jobs)

        val watchdog = Watchdog(sock, stallTimeoutMs)
        watchdog.start()
        val wire = Wire(output, watchdog)
        val error = AtomicReference<Throwable?>(null)
        val fail = { e: Throwable ->
            if (error.compareAndSet(null, e)) runCatching { sock.close() }   // the others may be blocked writing: let them go
        }
        val workers = (0 until minOf(lanes, maxOf(jobs.size, 1))).map { n ->
            Thread({
                try {
                    work(scheduler, book, wire, progress, watchdog, error)
                } catch (e: Throwable) {
                    fail(e)
                }
            }, "transfer-send-$n").also {
                it.isDaemon = true
                it.start()
            }
        }
        try {
            while (workers.any { it.isAlive }) {
                if (error.get() != null) break
                try {
                    tick(channel, wire)
                    // waits a moment for the receiver to speak, and ends at once if it has gone (the next tick then fails with the reason)
                    channel.awaitIncoming(sock, TICK_MS.toInt())
                } catch (e: Throwable) {
                    fail(e)
                    break
                }
            }
            workers.forEach { runCatching { it.join() } }
            error.get()?.let { throw if (cancelled) IOException("Cancelled") else it }
            if (cancelled) throw IOException("Cancelled")

            chosen.lastOrNull { it.sources.isNotEmpty() }?.let { progress.finish(it.id, it.sources.lastIndex) }
            wire.frame {
                writeByte(Protocol.FRAME_DONE)
                writeInt(Protocol.END_MARKER)
                flush()
            }
        } finally {
            scheduler.closeAll()
            watchdog.finish()
        }

        val failed = try {
            awaitAnswer(input, totalFiles)
        } catch (e: IOException) {
            // all of it was sent: the data is on the other side even though its last word did not reach us
            throw AckLostException(accepted, e)
        }
        return TransferResult(accepted, failed)
    }

    /** A worker: takes the next file that can move, sends it until it ends or is paused, and again, until nothing is left. */
    private fun work(
        scheduler: Scheduler,
        book: CancelBook,
        wire: Wire,
        progress: Progress,
        watchdog: Watchdog,
        error: AtomicReference<Throwable?>
    ) {
        val buf = ByteArray(Protocol.BUFFER_SIZE)
        var seen = pauses.version()
        while (error.get() == null) {
            if (cancelled) throw IOException("Cancelled")
            val job = scheduler.take()
            if (job == null) {
                if (scheduler.finished()) return
                seen = pauses.await(seen, TICK_MS)   // everything left is paused: wait for a resume, a cancel, or the others to end
                continue
            }
            var paused = false
            try {
                paused = sendFile(job, book, wire, progress, watchdog, buf, error)
            } finally {
                scheduler.release(job, paused)
            }
        }
    }

    /** The receiver's final answer; it may still say "cancelled" about a file before it. */
    private fun awaitAnswer(input: DataInputStream, totalFiles: Int): List<FailedFile> {
        while (true) {
            when (val type = input.readUnsignedByte()) {
                Protocol.MSG_CANCEL -> learn(slotOf(input.readInt(), input.readInt()))
                Protocol.MSG_PAUSE, Protocol.MSG_RESUME -> {
                    input.readInt()   // everything is sent: a pause that comes now holds nothing
                    input.readInt()
                }
                Protocol.MSG_FAILURES -> return input.readFailures(totalFiles)
                else -> throw IOException("Unexpected message from the receiver: $type")
            }
        }
    }

    /** Opens the file and, when the receiver holds a part of it, checks that part: carries on from it only if it is exactly ours. */
    private fun prepare(job: Job, buf: ByteArray, watchdog: Watchdog) {
        val held = job.held
        job.crc = CRC32()
        job.stream = job.source.open()
        job.start = 0L
        if (held != null && held.offset in 0..job.source.size) {
            val sameBytes = readIntoCrc(job.stream!!, held.offset, job.crc, buf) { watchdog.ping() } &&
                job.crc.value.toInt() == held.crc
            if (sameBytes) {
                job.start = held.offset
            } else {
                job.close()
                job.stream = job.source.open()
                job.crc = CRC32()
            }
        }
        job.prepared = true
    }

    /**
     * Sends [job] until it ends or is paused. true = it is paused half way (or before it began) and waits for a resume;
     * false = it ended: sent, cancelled before it began, or stopped half way.
     */
    private fun sendFile(
        job: Job,
        book: CancelBook,
        wire: Wire,
        progress: Progress,
        watchdog: Watchdog,
        buf: ByteArray,
        error: AtomicReference<Throwable?>
    ): Boolean {
        val groupId = job.groupId
        val fileIndex = job.index
        val slot = job.slot
        val size = job.source.size

        if (!job.begun) {
            // cancelled before it began: nothing is read, nothing is sent but the news
            if (book.isCancelled(slot)) return skipped(job, book, wire, progress)
            if (pauses.isPaused(groupId, fileIndex)) return true   // it waits; the others go on
            if (!job.prepared) {
                prepare(job, buf, watchdog)   // checking a big half-written file takes a while: the user may cancel or pause meanwhile
                if (book.isCancelled(slot)) return skipped(job, book, wire, progress)
                if (pauses.isPaused(groupId, fileIndex)) return true
            }
            wire.frame {
                writeByte(Protocol.FRAME_BEGIN)
                writeInt(groupId)
                writeInt(fileIndex)
                writeLong(job.start)
            }
            progress.skip(groupId, fileIndex, job.start)
            job.begun = true
            job.remaining = size - job.start
        }

        while (job.remaining > 0) {
            if (cancelled) throw IOException("Cancelled")
            if (error.get() != null) return false
            if (book.isCancelled(slot)) return aborted(job, book, wire, progress)
            if (pauses.isPaused(groupId, fileIndex)) return true
            val n = job.stream!!.read(buf, 0, minOf(buf.size.toLong(), job.remaining).toInt())
            if (n < 0) throw IOException("File changed during transfer: ${job.source.relPath}")
            wire.frame {
                writeByte(Protocol.FRAME_DATA)
                writeInt(groupId)
                writeInt(fileIndex)
                writeInt(n)
                write(buf, 0, n)
            }
            job.crc.update(buf, 0, n)
            job.remaining -= n
            progress.add(groupId, fileIndex, n)
        }
        // the point of no return: a file that is whole on the wire cannot be cancelled any more
        if (!book.freeze(slot)) return aborted(job, book, wire, progress)
        wire.frame {
            writeByte(Protocol.FRAME_END)
            writeInt(groupId)
            writeInt(fileIndex)
            writeInt(job.crc.value.toInt())
        }
        progress.skip(groupId, fileIndex, 0)   // a file with no bytes shows on the list once it has been sent
        job.close()
        listener?.onFileDone(groupId, fileIndex)
        return false
    }

    /** The file is not sent at all: the receiver is told with start -1; the bars move past its bytes. */
    private fun skipped(job: Job, book: CancelBook, wire: Wire, progress: Progress): Boolean {
        wire.frame {
            writeByte(Protocol.FRAME_BEGIN)
            writeInt(job.groupId)
            writeInt(job.index)
            writeLong(Protocol.START_SKIPPED)
        }
        progress.skip(job.groupId, job.index, job.source.size)
        book.finish(job.slot)
        job.close()
        return false
    }

    /** The file stops half way: the receiver is told; the bars move past what was not sent. */
    private fun aborted(job: Job, book: CancelBook, wire: Wire, progress: Progress): Boolean {
        wire.frame {
            writeByte(Protocol.FRAME_ABORT)
            writeInt(job.groupId)
            writeInt(job.index)
        }
        progress.skip(job.groupId, job.index, job.remaining)
        book.finish(job.slot)
        job.close()
        return false
    }

    private companion object {
        /** How often the connection is looked after, and how often a waiting worker looks for a resume. */
        const val TICK_MS = 50L
    }
}
