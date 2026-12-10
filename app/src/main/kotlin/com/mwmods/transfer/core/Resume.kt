// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.core

import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.CRC32

/*
 * Resuming a transfer that broke.
 *
 * What the receiver remembers is a "ledger" of the files that arrived complete (and verified) during a batch that
 * did not finish, and the sinks keep the half-written file (see FileSink in IO.kt). The next attempt offers the
 * same files again, and every file is recognised by a key made of what identifies it, not by anything that only
 * lives as long as one connection: the phone may even have been restarted in between.
 *
 * Pure JVM code, unit-tested on a desktop.
 */

/** A file that arrived complete: its CRC32 and where it was put (opaque text, given back to FileSink.hasComplete). */
data class DoneFile(val crc: Int, val location: String)

interface ResumeLedger {
    /** The complete file with this key, or null. */
    fun done(key: String): DoneFile?

    fun markDone(key: String, crc: Int, location: String)

    fun forget(key: String)

    /** Make what was recorded survive the app being closed (called when a transfer breaks). */
    fun flush() {}
}

/** The ledger of a receiver that does not resume. */
object NoLedger : ResumeLedger {
    override fun done(key: String): DoneFile? = null
    override fun markDone(key: String, crc: Int, location: String) {}
    override fun forget(key: String) {}
}

/** A ledger in memory only (tests, and phones that never persist it). */
class MemoryLedger : ResumeLedger {
    private val map = ConcurrentHashMap<String, DoneFile>()
    override fun done(key: String): DoneFile? = map[key]
    override fun markDone(key: String, crc: Int, location: String) {
        map[key] = DoneFile(crc, location)
    }
    override fun forget(key: String) {
        map.remove(key)
    }
    val size: Int get() = map.size
}

object ResumeKeys {
    private fun sha256(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /** What identifies one file across attempts: what kind of group it is in, which app, its path and its size. */
    fun fileKey(group: GroupOffer, file: FileEntry): String =
        sha256(
            group.kind.code.toString() + "|" + group.meta[Meta.PACKAGE].orEmpty() + "|" +
                group.meta[Meta.VERSION_CODE].orEmpty() + "|" + file.relPath + "|" + file.size
        ).take(32)

    /** What identifies a whole offer: the same files offered again give the same key. */
    fun offerKey(offers: List<GroupOffer>): String {
        val text = StringBuilder()
        for (g in offers) {
            text.append(g.id).append('|').append(g.kind.code).append('|').append(g.title).append('|')
            for (f in g.files) text.append(f.relPath).append(':').append(f.size).append(';')
            text.append('\n')
        }
        return sha256(text.toString()).take(32)
    }
}

/** CRC32 of exactly [length] bytes of [stream]; the bytes also go into [crc], so it can carry on after them. */
internal fun readIntoCrc(stream: InputStream, length: Long, crc: CRC32, buf: ByteArray, onChunk: () -> Unit = {}): Boolean {
    var left = length
    while (left > 0) {
        val n = stream.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
        if (n < 0) return false
        crc.update(buf, 0, n)
        left -= n
        onChunk()
    }
    return true
}
