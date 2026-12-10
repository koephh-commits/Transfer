// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.core

import java.io.BufferedInputStream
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
) {
    @Volatile private var cancelled = false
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

    private fun slot(groupId: Int, fileIndex: Int): Long = (groupId.toLong() shl 32) or (fileIndex.toLong() and 0xFFFFFFFFL)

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

        // What the receiver already holds of these files (it may take a while to read a big half-written file).
        sock.soTimeout = Protocol.RESUME_TIMEOUT_MS
        val resume = HashMap<Long, ResumeEntry>()
        for (entry in input.readResume(totalFiles)) resume[slot(entry.groupId, entry.fileIndex)] = entry
        sock.soTimeout = Protocol.USER_DECISION_TIMEOUT_MS

        val progress = Progress(chosen.sumOf { g -> g.sources.sumOf { it.size } }, listener)
        val buf = ByteArray(Protocol.BUFFER_SIZE)

        val watchdog = Watchdog(sock, stallTimeoutMs)
        watchdog.start()
        try {
            for (group in chosen) {
                for ((index, source) in group.sources.withIndex()) {
                    sendFile(source, output, buf, progress, watchdog, group.id, index, resume[slot(group.id, index)])
                    listener?.onFileDone(group.id, index)
                }
            }
            output.writeInt(Protocol.END_MARKER)
            output.flush()
        } finally {
            watchdog.finish()
        }

        val failed = try {
            input.readFailures(totalFiles)
        } catch (e: IOException) {
            // all of it was sent: the data is on the other side even though its last word did not reach us
            throw AckLostException(accepted, e)
        }
        return TransferResult(accepted, failed)
    }

    private fun sendFile(
        source: FileSource,
        output: DataOutputStream,
        buf: ByteArray,
        progress: Progress,
        watchdog: Watchdog,
        groupId: Int,
        fileIndex: Int,
        held: ResumeEntry?
    ) {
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
            }

            output.writeLong(start)
            progress.skip(start)
            var remaining = source.size - start
            while (remaining > 0) {
                if (cancelled) throw IOException("Cancelled")
                val n = stream.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                if (n < 0) throw IOException("File changed during transfer: ${source.relPath}")
                output.write(buf, 0, n)
                crc.update(buf, 0, n)
                remaining -= n
                progress.add(groupId, fileIndex, n)
                watchdog.ping()
            }
            output.writeInt(crc.value.toInt())
        } finally {
            runCatching { stream.close() }
        }
    }
}
