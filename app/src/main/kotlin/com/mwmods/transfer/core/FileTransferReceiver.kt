// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.core

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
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
) : FileCanceller {
    @Volatile private var cancelled = false
    @Volatile private var socket: Socket? = null
    @Volatile private var book: CancelBook? = null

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
                true
            }
            CancelBook.Request.ALREADY -> true
            else -> false
        }
    }

    /** The sender says a file was cancelled there: nothing of it is wanted any more. */
    private fun learn(slot: Long) {
        val b = book ?: return
        if (b.learned(slot)) listener?.onFileCancelled(groupOfSlot(slot), fileOfSlot(slot))
    }

    /** Tells the sender about files cancelled here since the last time. */
    private fun tell(output: DataOutputStream) {
        val slots = book?.takeUntold() ?: return
        if (slots.isEmpty()) return
        for (slot in slots) output.writeCancelMessage(groupOfSlot(slot), fileOfSlot(slot))
        output.flush()
    }

    private fun readNotice(input: DataInputStream) {
        learn(slotOf(input.readInt(), input.readInt()))
    }

    /** The next START; notices that come before it ("this file was cancelled") are taken in on the way. */
    private fun readStart(input: DataInputStream): Long {
        while (true) {
            val value = input.readLong()
            if (value == Protocol.START_NOTICE) {
                readNotice(input)
                continue
            }
            if (value < Protocol.START_SKIPPED) throw NonRetryableException("Bad start marker $value")
            return value
        }
    }

    /** The next chunk length (> 0), [Protocol.CHUNK_END] or [Protocol.CHUNK_ABORT]; notices on the way are taken in. */
    private fun readChunk(input: DataInputStream): Int {
        while (true) {
            val value = input.readInt()
            if (value == Protocol.CHUNK_NOTICE) {
                readNotice(input)
                continue
            }
            if (value < Protocol.CHUNK_ABORT) throw NonRetryableException("Bad chunk marker $value")
            return value
        }
    }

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

        val progress = Progress(chosen.sumOf { it.totalBytes }, listener)
        val failed = ArrayList<FailedFile>()

        for (group in chosen) {
            val sink = sinks.getValue(group.id)
            for ((index, file) in group.files.withIndex()) {
                if (cancelled) throw IOException("Cancelled")
                val slot = slotOf(group.id, index)
                val hold = held[slot]
                tell(output)   // the sender hears about files cancelled here as early as it can

                // The sender may need a while to check what we hold (it reads the same bytes of its own file).
                if (hold != null) sock.soTimeout = Protocol.RESUME_TIMEOUT_MS
                val start = readStart(input)
                if (hold != null) sock.soTimeout = Protocol.IO_TIMEOUT_MS

                if (start == Protocol.START_SKIPPED) {
                    // this file is not coming: it was cancelled before it began (on either phone)
                    learn(slot)
                    runCatching { sink.discard(file.relPath) }   // what an earlier attempt left of it is not wanted either
                    progress.skip(file.size)
                    book.finish(slot)
                    continue
                }

                // crc == null: the file is already complete here, nothing will be written
                val crc: CRC32? = when {
                    hold is Held.Complete && start == file.size -> null
                    hold is Held.Partial && start == hold.length -> hold.crc
                    start == 0L -> CRC32()   // the sender did not accept what we hold (or we hold nothing): from the start
                    else -> throw NonRetryableException("Unexpected start offset $start for ${file.relPath}")
                }
                progress.skip(start)
                var counted = start   // how much of this file the bar has passed

                // Cancelled here while the sender was already on its way: what it sends of this file is read and thrown away.
                var dropped = book.isCancelled(slot)
                var opened = false
                var aborted = false
                var out: OutputStream? = null
                try {
                    if (dropped) {
                        runCatching { sink.discard(file.relPath) }
                    } else if (crc != null) {
                        out = try {
                            if (start > 0) sink.openResume(file.relPath, start) else sink.open(file.relPath)
                        } catch (e: Throwable) {
                            runCatching { sink.discard(file.relPath) }   // never loop on a partial file that cannot be opened
                            throw e
                        }
                        opened = true
                    }
                    while (true) {
                        if (!dropped && book.isCancelled(slot)) {
                            dropped = true
                            runCatching { out?.close() }
                            out = null
                            runCatching { sink.discard(file.relPath) }
                        }
                        tell(output)
                        val n = readChunk(input)
                        if (n == Protocol.CHUNK_END) break
                        if (n == Protocol.CHUNK_ABORT) {
                            aborted = true
                            break
                        }
                        if (n > file.size - counted) throw NonRetryableException("More data than the file has: ${file.relPath}")
                        var left = n
                        while (left > 0) {
                            val r = input.read(buf, 0, minOf(buf.size, left))
                            if (r < 0) throw EOFException("Connection closed mid-file: ${file.relPath}")
                            out?.write(buf, 0, r)
                            crc?.update(buf, 0, r)
                            left -= r
                            counted += r
                            progress.add(group.id, index, r)
                        }
                    }
                    out?.close()
                    out = null
                } catch (e: Throwable) {
                    runCatching { out?.close() }
                    // A cut connection keeps what arrived, so the next attempt continues from here. A cancel does not.
                    if (opened && !dropped) {
                        if (cancelled) runCatching { sink.discard(file.relPath) } else runCatching { sink.suspend(file.relPath) }
                    }
                    runCatching { ledger.flush() }
                    throw e
                }

                if (aborted) {
                    // the sender stopped this file half way (the user cancelled it there): no CRC follows
                    learn(slot)
                    if (opened && !dropped) runCatching { sink.discard(file.relPath) }
                    progress.skip(file.size - counted)
                    book.finish(slot)
                    continue
                }

                val expected = input.readInt()
                if (counted != file.size) throw NonRetryableException("The sender ended ${file.relPath} early")
                if (dropped) {
                    book.finish(slot)   // cancelled here: all of it came, none of it is kept
                    continue
                }
                if (!book.freeze(slot)) {
                    // cancelled in the very last moment: not committed
                    if (opened) runCatching { sink.discard(file.relPath) }
                    continue
                }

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

        chosen.lastOrNull { it.files.isNotEmpty() }?.let { progress.finish(it.id, it.files.lastIndex) }
        try {
            if (input.readInt() != Protocol.END_MARKER) throw IOException("Missing end marker")
        } catch (e: Throwable) {
            runCatching { ledger.flush() }
            throw e
        }
        val answered = try {
            tell(output)
            output.writeByte(Protocol.MSG_FAILURES)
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
