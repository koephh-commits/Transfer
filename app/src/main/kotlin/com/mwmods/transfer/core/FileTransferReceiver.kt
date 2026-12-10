// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.core

import java.io.BufferedInputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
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
    private val listener: TransferListener? = null
) {
    @Volatile private var cancelled = false
    @Volatile private var socket: Socket? = null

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

    private fun slot(groupId: Int, fileIndex: Int): Long = (groupId.toLong() shl 32) or (fileIndex.toLong() and 0xFFFFFFFFL)

    /**
     * The receiving half, over an already authenticated channel. Used directly by two-way sessions
     * (Session.kt), where either phone can be the one that receives a batch.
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
                resolver.sinkFor(group)?.let { sinks[group.id] = it }
            }
        }
        output.writeAccept(sinks.keys)
        if (sinks.isEmpty()) return TransferResult(emptySet(), emptyList())

        val chosen = offers.filter { it.id in sinks }
        val ledger = resolver.ledger()
        val buf = ByteArray(Protocol.BUFFER_SIZE)

        // What an earlier attempt left of these files: complete ones are skipped, a half-written one is continued.
        val held = HashMap<Long, Held>()
        val resume = ArrayList<ResumeEntry>()
        for (group in chosen) {
            val sink = sinks.getValue(group.id)
            for ((index, file) in group.files.withIndex()) {
                if (cancelled) throw IOException("Cancelled")
                val key = ResumeKeys.fileKey(group, file)
                val done = ledger.done(key)
                if (done != null) {
                    if (sink.hasComplete(done.location, file.size)) {
                        held[slot(group.id, index)] = Held.Complete(done.crc)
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
                        held[slot(group.id, index)] = Held.Partial(length, crc)
                        resume.add(ResumeEntry(group.id, index, length, crc.value.toInt()))
                    } else {
                        runCatching { sink.discard(file.relPath) }   // unreadable: start this file over
                    }
                }
            }
        }
        output.writeResume(resume)

        val progress = Progress(chosen.sumOf { it.totalBytes }, listener)
        val failed = ArrayList<FailedFile>()

        for (group in chosen) {
            val sink = sinks.getValue(group.id)
            for ((index, file) in group.files.withIndex()) {
                if (cancelled) throw IOException("Cancelled")
                val hold = held[slot(group.id, index)]

                // The sender may need a while to check what we hold (it reads the same bytes of its own file).
                if (hold != null) sock.soTimeout = Protocol.RESUME_TIMEOUT_MS
                val start = input.readLong()
                if (hold != null) sock.soTimeout = Protocol.IO_TIMEOUT_MS

                // crc == null: the file is already complete here, nothing will be written
                val crc: CRC32? = when {
                    hold is Held.Complete && start == file.size -> null
                    hold is Held.Partial && start == hold.length -> hold.crc
                    start == 0L -> CRC32()   // the sender did not accept what we hold (or we hold nothing): from the start
                    else -> throw NonRetryableException("Unexpected start offset $start for ${file.relPath}")
                }
                progress.skip(start)

                if (crc != null) {
                    val resumed = start > 0
                    val out = try {
                        if (resumed) sink.openResume(file.relPath, start) else sink.open(file.relPath)
                    } catch (e: Throwable) {
                        runCatching { sink.discard(file.relPath) }   // never loop on a partial file that cannot be opened
                        throw e
                    }
                    try {
                        out.use { stream ->
                            var remaining = file.size - start
                            while (remaining > 0) {
                                val n = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                                if (n < 0) throw EOFException("Connection closed mid-file: ${file.relPath}")
                                stream.write(buf, 0, n)
                                crc.update(buf, 0, n)
                                remaining -= n
                                progress.add(group.id, index, n)
                            }
                        }
                    } catch (e: Throwable) {
                        // A cut connection keeps what arrived, so the next attempt continues from here. A cancel does not.
                        if (cancelled) runCatching { sink.discard(file.relPath) } else runCatching { sink.suspend(file.relPath) }
                        runCatching { ledger.flush() }
                        throw e
                    }
                }

                val expected = input.readInt()
                val actual = crc?.value?.toInt() ?: (hold as Held.Complete).crc
                val key = ResumeKeys.fileKey(group, file)
                if (expected != actual) {
                    if (crc != null) sink.discard(file.relPath)
                    ledger.forget(key)
                    failed.add(FailedFile(group.id, index))
                } else {
                    if (crc != null) ledger.markDone(key, actual, sink.commit(file.relPath))
                    listener?.onFileDone(group.id, index)
                }
            }
        }

        try {
            if (input.readInt() != Protocol.END_MARKER) throw IOException("Missing end marker")
        } catch (e: Throwable) {
            runCatching { ledger.flush() }
            throw e
        }
        val answered = try {
            output.writeFailures(failed)
            true
        } catch (e: IOException) {
            false   // everything is here; the sender will learn it when it retries (every file is skipped then)
        }
        if (answered && failed.isEmpty()) {
            // the batch is over: nothing is left to resume
            for (group in chosen) for (file in group.files) ledger.forget(ResumeKeys.fileKey(group, file))
        }
        runCatching { ledger.flush() }
        return TransferResult(sinks.keys.toSet(), failed)
    }
}
