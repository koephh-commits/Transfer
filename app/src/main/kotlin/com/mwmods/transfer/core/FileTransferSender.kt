// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.core

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.zip.CRC32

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
    private val stallTimeoutMs: Long = Protocol.STALL_TIMEOUT_MS
) : FileCanceller {
    @Volatile private var cancelled = false
    @Volatile private var book: CancelBook? = null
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
                true
            }
            CancelBook.Request.ALREADY -> true
            else -> false
        }
    }

    /** The receiver cancelled a file: it is dropped when its turn comes (or at once when it is the one moving). */
    private fun learn(slot: Long) {
        val b = book ?: return
        if (b.learned(slot)) listener?.onFileCancelled(groupOfSlot(slot), fileOfSlot(slot))
    }

    /** Takes in what the receiver said meanwhile; never waits. */
    private fun listen(channel: SecureStreams) {
        while (channel.hasIncoming()) {
            when (val type = channel.input.readUnsignedByte()) {
                Protocol.MSG_CANCEL -> learn(slotOf(channel.input.readInt(), channel.input.readInt()))
                else -> throw IOException("Unexpected message from the receiver: $type")
            }
        }
    }

    /** Tells the receiver about files cancelled here. [atStart] = we are between two files, otherwise between two chunks. */
    private fun tell(output: DataOutputStream, atStart: Boolean) {
        val b = book ?: return
        for (slot in b.takeUntold()) {
            if (atStart) output.writeLong(Protocol.START_NOTICE) else output.writeInt(Protocol.CHUNK_NOTICE)
            output.writeInt(groupOfSlot(slot))
            output.writeInt(fileOfSlot(slot))
        }
    }

    /**
     * The transfer itself, over an already authenticated channel. Used directly by two-way sessions
     * (Session.kt), where either phone can be the one that sends a batch.
     */
    internal fun transmit(sock: Socket, channel: SecureStreams): TransferResult {
        val input = channel.input
        val output = channel.output
        listener?.onConnected()

        val offers = groups.map { it.offer }
        output.writeOffer(offers)

        // The receiver may be showing a "what do you want to receive?" screen.
        sock.soTimeout = Protocol.USER_DECISION_TIMEOUT_MS
        val accepted = input.readAccept(offers)
        if (accepted.isEmpty()) return TransferResult(emptySet(), emptyList())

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

        val progress = Progress(chosen.sumOf { g -> g.sources.sumOf { it.size } }, listener)
        val buf = ByteArray(Protocol.BUFFER_SIZE)

        val watchdog = Watchdog(sock, stallTimeoutMs)
        watchdog.start()
        try {
            for (group in chosen) {
                for ((index, source) in group.sources.withIndex()) {
                    val sent = sendFile(source, channel, book, buf, progress, watchdog, group.id, index, resume[slotOf(group.id, index)])
                    if (sent) listener?.onFileDone(group.id, index)
                }
            }
            chosen.lastOrNull { it.sources.isNotEmpty() }?.let { progress.finish(it.id, it.sources.lastIndex) }
            output.writeInt(Protocol.END_MARKER)
            output.flush()
        } finally {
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

    /** The receiver's final answer; it may still say "cancelled" about a file before it. */
    private fun awaitAnswer(input: DataInputStream, totalFiles: Int): List<FailedFile> {
        while (true) {
            when (val type = input.readUnsignedByte()) {
                Protocol.MSG_CANCEL -> learn(slotOf(input.readInt(), input.readInt()))
                Protocol.MSG_FAILURES -> return input.readFailures(totalFiles)
                else -> throw IOException("Unexpected message from the receiver: $type")
            }
        }
    }

    /** Sends one file. false = it was cancelled (by either phone) and not sent, or not all of it. */
    private fun sendFile(
        source: FileSource,
        channel: SecureStreams,
        book: CancelBook,
        buf: ByteArray,
        progress: Progress,
        watchdog: Watchdog,
        groupId: Int,
        fileIndex: Int,
        held: ResumeEntry?
    ): Boolean {
        val output = channel.output
        val slot = slotOf(groupId, fileIndex)

        // cancelled before it began: nothing is read, nothing is sent but the news
        listen(channel)
        tell(output, atStart = true)
        if (book.isCancelled(slot)) return skipped(output, book, progress, slot, source.size)

        var crc = CRC32()
        var stream = source.open()
        try {
            var start = 0L
            if (held != null && held.offset in 0..source.size) {
                // The receiver has the first [offset] bytes: carry on only if they are exactly ours.
                val sameBytes = readIntoCrc(stream, held.offset, crc, buf) { watchdog.ping() } &&
                    crc.value.toInt() == held.crc
                if (sameBytes) {
                    start = held.offset
                } else {
                    stream.close()
                    stream = source.open()
                    crc = CRC32()
                }
                // checking a big half-written file takes a while: the user may have cancelled it meanwhile
                listen(channel)
                tell(output, atStart = true)
                if (book.isCancelled(slot)) return skipped(output, book, progress, slot, source.size)
            }

            output.writeLong(start)
            progress.skip(start)
            var remaining = source.size - start
            while (remaining > 0) {
                if (cancelled) throw IOException("Cancelled")
                listen(channel)
                tell(output, atStart = false)
                if (book.isCancelled(slot)) return aborted(output, book, progress, slot, remaining)
                val n = stream.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                if (n < 0) throw IOException("File changed during transfer: ${source.relPath}")
                output.writeInt(n)
                output.write(buf, 0, n)
                crc.update(buf, 0, n)
                remaining -= n
                progress.add(groupId, fileIndex, n)
                watchdog.ping()
            }
            listen(channel)
            tell(output, atStart = false)
            // the point of no return: a file that is whole on the wire cannot be cancelled any more
            if (!book.freeze(slot)) return aborted(output, book, progress, slot, 0)
            output.writeInt(Protocol.CHUNK_END)
            output.writeInt(crc.value.toInt())
            return true
        } finally {
            runCatching { stream.close() }
        }
    }

    /** The file is not sent at all: the receiver is told with START = -1; the bar moves past its bytes. */
    private fun skipped(output: DataOutputStream, book: CancelBook, progress: Progress, slot: Long, size: Long): Boolean {
        output.writeLong(Protocol.START_SKIPPED)
        progress.skip(size)
        book.finish(slot)
        return false
    }

    /** The file stops half way: the receiver is told with a chunk of -1; the bar moves past what was not sent. */
    private fun aborted(output: DataOutputStream, book: CancelBook, progress: Progress, slot: Long, remaining: Long): Boolean {
        output.writeInt(Protocol.CHUNK_ABORT)
        progress.skip(remaining)
        book.finish(slot)
        return false
    }
}
