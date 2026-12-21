// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.core

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** Something the sender can stream. Later: APK files, SAF documents, etc. */
interface FileSource {
    val relPath: String
    val size: Long
    fun open(): InputStream

    /** A stream positioned at [offset] (HTTP range requests). Override where seeking beats skipping. */
    fun openAt(offset: Long): InputStream {
        val stream = open()
        var left = offset
        while (left > 0) {
            val skipped = stream.skip(left)
            if (skipped > 0) {
                left -= skipped
            } else {
                if (stream.read() < 0) break
                left--
            }
        }
        return stream
    }
}

/**
 * Where the receiver writes the files of ONE group.
 *
 * The first two functions are all a sink needs. The others let an interrupted transfer continue: the defaults mean
 * "this sink cannot resume" (a broken file is simply dropped, like before).
 */
interface FileSink {
    /** Starts the file from the beginning, replacing anything an earlier attempt left of it. */
    fun open(relPath: String): OutputStream

    /** Remove a partially written / corrupt file. */
    fun discard(relPath: String)

    /** The file arrived complete and its CRC matched: from now on it is a finished file. Returns where it ended up. */
    fun commit(relPath: String): String = ""

    /** Bytes of this file that an interrupted attempt left (0 = none). Only meaningful for resumable sinks. */
    fun partialLength(relPath: String, size: Long): Long = 0

    /** The bytes [partialLength] counted. */
    fun readPartial(relPath: String): InputStream = throw UnsupportedOperationException("This sink cannot resume")

    /** Continues the partial file: what is written goes after its first [length] bytes. */
    fun openResume(relPath: String, length: Long): OutputStream = throw UnsupportedOperationException("This sink cannot resume")

    /** The connection broke while the file was being written: keep what arrived for the next attempt (default: drop it). */
    fun suspend(relPath: String) = discard(relPath)

    /** Is the file that [commit] reported as [location] still there, complete? */
    fun hasComplete(location: String, size: Long): Boolean = false
}

/** Return null to refuse a group (e.g. no permission to write there): it is then never accepted. */
fun interface DestinationResolver {
    fun sinkFor(group: GroupOffer): FileSink?

    /** What arrived complete during a transfer that did not finish; lets the next attempt skip it. */
    fun ledger(): ResumeLedger = NoLedger
}

interface TransferListener {
    fun onConnected() {}

    /** Both sides know what was accepted: these groups, in this order, are about to move (see BatchPlan). */
    fun onPlan(groups: List<GroupOffer>) {}

    /** Throttled to ~10 calls/second. Totals cover all accepted groups. */
    fun onProgress(groupId: Int, fileIndex: Int, doneBytes: Long, totalBytes: Long) {}
    fun onFileDone(groupId: Int, fileIndex: Int) {}

    /**
     * Where the lines of the list stand: those that moved since the last call, each with the bytes of it that are in (see
     * [LineProgress]). Several files move at once, so a call can carry several lines. Throttled with [onProgress]. May be
     * called from any thread.
     */
    fun onLinesProgress(lines: List<LineProgress>) {}

    /** The user (on either phone) cancelled this file: it will not arrive, the rest carries on. May be called from any thread. */
    fun onFileCancelled(groupId: Int, fileIndex: Int) {}

    /**
     * The user (on either phone) paused or resumed this line ([fileIndex] -1 = a whole group): while it is paused the batch
     * waits at it. May be called from any thread.
     */
    fun onFilePaused(groupId: Int, fileIndex: Int, paused: Boolean) {}
}

/**
 * One line of the progress list (see BatchPlan.items) and how many of its bytes are in. [fileIndex] is -1 when the line is a
 * whole group (an app, its OBB, its data). A line of a file with no bytes is reported with 0 once its turn has come.
 */
class LineProgress(
    val groupId: Int,
    val fileIndex: Int,
    val doneBytes: Long,
    /** Where the line sits in the list (the same order as BatchPlan.items); the screen uses it to find the line without searching. */
    val line: Int = -1
)

class SendGroup(
    val id: Int,
    val kind: GroupKind,
    val title: String,
    val meta: Map<String, String>,
    val sources: List<FileSource>
) {
    val offer = GroupOffer(id, kind, title, meta, sources.map { FileEntry(it.relPath, it.size) })

    init {
        require(offer.isWellFormed()) { "Group $id has an unsafe path or a missing/invalid package name" }
    }
}

// ---------------------------------------------------------------- java.io.File implementations

class JavaFileSource(private val file: File, override val relPath: String) : FileSource {
    override val size: Long = file.length()
    override fun open(): InputStream = FileInputStream(file)

    override fun openAt(offset: Long): InputStream {
        val stream = FileInputStream(file)
        stream.channel.position(offset)
        return stream
    }

    companion object {
        /** All files under [root], with paths relative to it (e.g. an Android/obb/<pkg> folder). */
        fun fromDirectory(root: File): List<JavaFileSource> =
            root.walkTopDown()
                .filter { it.isFile }
                .map { JavaFileSource(it, it.relativeTo(root).invariantSeparatorsPath) }
                .sortedBy { it.relPath }
                .toList()
    }
}

/**
 * Plain files. With [resumable] the file is written under a hidden temporary name next to its final place
 * (".mw-<hash>.part") and only gets its real name once it is complete and verified (see [commit]); what a broken
 * transfer leaves can then be continued. Without it a file is written straight to its name, as always.
 */
class JavaFileSink(
    root: File,
    private val overwrite: Boolean = false,
    private val resumable: Boolean = false
) : FileSink {
    private val rootCanonical: File = root.canonicalFile
    private val chosen = HashMap<String, File>()

    private fun resolve(relPath: String): File {
        if (!Protocol.isSafeRelPath(relPath)) throw IOException("Unsafe path: $relPath")
        val f = File(rootCanonical, relPath).canonicalFile
        if (!f.path.startsWith(rootCanonical.path + File.separator)) {
            throw IOException("Path escapes destination: $relPath")
        }
        return f
    }

    private fun partOf(relPath: String): File {
        val final = resolve(relPath)
        return File(final.parentFile, PART_PREFIX + hashOf(relPath) + PART_SUFFIX)
    }

    override fun open(relPath: String): OutputStream {
        if (resumable) {
            val part = partOf(relPath)
            part.parentFile?.mkdirs()
            chosen[relPath] = part
            return FileOutputStream(part)   // starts from scratch: replaces an old partial file
        }
        var target = resolve(relPath)
        target.parentFile?.mkdirs()
        if (!overwrite && target.exists()) target = uniquify(target)
        chosen[relPath] = target
        return FileOutputStream(target)
    }

    override fun discard(relPath: String) {
        if (resumable) {
            chosen.remove(relPath)
            runCatching { partOf(relPath).delete() }
        } else {
            chosen.remove(relPath)?.delete()
        }
    }

    override fun commit(relPath: String): String {
        if (!resumable) return chosen[relPath]?.absolutePath ?: ""
        val part = chosen.remove(relPath) ?: partOf(relPath)
        var target = resolve(relPath)
        if (!overwrite && target.exists()) target = uniquify(target)
        if (target.exists()) target.delete()
        if (!part.renameTo(target)) {
            // another file system: copy, then drop the temporary file
            part.copyTo(target, overwrite = true)
            part.delete()
        }
        return target.absolutePath
    }

    override fun partialLength(relPath: String, size: Long): Long {
        if (!resumable) return 0
        val part = partOf(relPath)
        if (!part.isFile) return 0
        val length = part.length()
        if (length <= 0) return 0
        if (length >= size) {
            // cannot be a part of this file (a complete file would have been renamed): start over
            part.delete()
            return 0
        }
        return length
    }

    override fun readPartial(relPath: String): InputStream = FileInputStream(partOf(relPath))

    override fun openResume(relPath: String, length: Long): OutputStream {
        if (!resumable) throw UnsupportedOperationException("This sink cannot resume")
        val part = partOf(relPath)
        val out = FileOutputStream(part, true)   // appends
        try {
            out.channel.truncate(length)         // in case more than [length] bytes are there
        } catch (e: IOException) {
            out.close()
            throw e
        }
        chosen[relPath] = part
        return out
    }

    override fun suspend(relPath: String) {
        if (resumable) chosen.remove(relPath) else discard(relPath)
    }

    override fun hasComplete(location: String, size: Long): Boolean {
        if (!resumable || location.isEmpty()) return false
        val f = File(location)
        return f.isFile && f.length() == size
    }

    private fun uniquify(f: File): File {
        val base = f.nameWithoutExtension
        val ext = f.extension.let { if (it.isEmpty()) "" else ".$it" }
        return generateSequence(1) { it + 1 }
            .map { File(f.parentFile, "$base ($it)$ext") }
            .first { !it.exists() }
    }

    companion object {
        const val PART_PREFIX = ".mw-"
        const val PART_SUFFIX = ".part"

        /** Whether [name] is the temporary file of a transfer in progress. */
        fun isPartName(name: String): Boolean = name.startsWith(PART_PREFIX) && name.endsWith(PART_SUFFIX)

        private fun hashOf(relPath: String): String {
            val digest = java.security.MessageDigest.getInstance("SHA-1").digest(relPath.toByteArray(Charsets.UTF_8))
            return digest.take(8).joinToString("") { "%02x".format(it) }
        }
    }
}

/**
 * Destinations that work with plain java.io.File.
 *
 * Android/data and Android/obb of OTHER apps are only reachable this way on Android 10 (API 29)
 * and below. Pass allowAndroidDirs = (Build.VERSION.SDK_INT <= 29). When false, APP_DATA and OBB
 * groups are refused. On Android 11+ a SAF-based resolver has to be used instead.
 */
class LegacyDestinationResolver(
    private val downloadsDir: File,
    private val externalRoot: File,
    private val allowAndroidDirs: Boolean
) : DestinationResolver {

    override fun sinkFor(group: GroupOffer): FileSink? {
        val pkg = group.meta[Meta.PACKAGE].orEmpty()
        val packageOk = Protocol.isValidPackageName(pkg)
        return when (group.kind) {
            GroupKind.FILE -> JavaFileSink(downloadsDir)
            GroupKind.APP -> JavaFileSink(File(downloadsDir, "Apps"), overwrite = true)
            GroupKind.APP_DATA ->
                if (allowAndroidDirs && packageOk) JavaFileSink(File(externalRoot, "Android/data/$pkg"), overwrite = true) else null
            GroupKind.OBB ->
                if (allowAndroidDirs && packageOk) JavaFileSink(File(externalRoot, "Android/obb/$pkg"), overwrite = true) else null
        }
    }
}

/**
 * Counts what has moved, for the whole batch and for every line of the list, and throttles the callbacks so the UI thread
 * of a weak phone is not flooded. Several files move at once, so everything here is safe to call from any thread.
 *
 * The lines are the same as BatchPlan.items: one per file in a group of ordinary files, one per group otherwise.
 */
internal class Progress(chosen: List<GroupOffer>, private val listener: TransferListener?) {
    private class GroupLines(val base: Int, val perFile: Boolean)

    private val total = chosen.sumOf { it.totalBytes }
    private val groups = HashMap<Int, GroupLines>()
    private val lineGroup: IntArray
    private val lineFile: IntArray
    private val lineDone: LongArray
    private val dirty = ArrayList<Int>()
    private val isDirty: BooleanArray

    private var done = 0L
    private var emitted = -1L
    private var lastEmitNs = System.nanoTime() - 1_000_000_000L

    init {
        var count = 0
        for (group in chosen) count += if (group.kind == GroupKind.FILE) group.files.size else 1
        lineGroup = IntArray(count)
        lineFile = IntArray(count)
        lineDone = LongArray(count) { -1L }
        isDirty = BooleanArray(count)
        var at = 0
        for (group in chosen) {
            val perFile = group.kind == GroupKind.FILE
            groups[group.id] = GroupLines(at, perFile)
            if (perFile) {
                for (index in group.files.indices) {
                    lineGroup[at] = group.id
                    lineFile[at] = index
                    at++
                }
            } else {
                lineGroup[at] = group.id
                lineFile[at] = -1
                at++
            }
        }
    }

    private fun lineOf(groupId: Int, fileIndex: Int): Int {
        val g = groups[groupId] ?: return -1
        val line = if (g.perFile) g.base + fileIndex else g.base
        return if (line in lineDone.indices) line else -1
    }

    private fun bump(groupId: Int, fileIndex: Int, bytes: Long) {
        val line = lineOf(groupId, fileIndex)
        if (line < 0) return
        lineDone[line] = maxOf(lineDone[line], 0L) + bytes
        if (!isDirty[line]) {
            isDirty[line] = true
            dirty.add(line)
        }
    }

    /**
     * Bytes that need not travel (the receiver already has them, or the file was cancelled): the bars pass them. Also the
     * way a file with no bytes (or whose turn has come) shows on the list: call it with 0.
     */
    @Synchronized
    fun skip(groupId: Int, fileIndex: Int, bytes: Long) {
        done += bytes
        bump(groupId, fileIndex, bytes)
    }

    @Synchronized
    fun add(groupId: Int, fileIndex: Int, bytes: Int) {
        done += bytes
        bump(groupId, fileIndex, bytes.toLong())
        val now = System.nanoTime()
        if (done == total || now - lastEmitNs >= 100_000_000L) emit(groupId, fileIndex, now)
    }

    /** All files have been dealt with: reports where the bars ended, which only [skip] may have moved last. */
    @Synchronized
    fun finish(groupId: Int, fileIndex: Int) {
        if (done > 0 && done != emitted) {
            emit(groupId, fileIndex, System.nanoTime())
        } else if (dirty.isNotEmpty()) {
            emitLines()
        }
    }

    private fun emit(groupId: Int, fileIndex: Int, now: Long) {
        lastEmitNs = now
        emitted = done
        emitLines()
        listener?.onProgress(groupId, fileIndex, done, total)
    }

    private fun emitLines() {
        if (dirty.isEmpty()) return
        val lines = ArrayList<LineProgress>(dirty.size)
        for (line in dirty) {
            isDirty[line] = false
            lines.add(LineProgress(lineGroup[line], lineFile[line], lineDone[line], line))
        }
        dirty.clear()
        listener?.onLinesProgress(lines)
    }
}

/**
 * Lets several files use one sink at once: the calls on the sink itself (creating a file, finishing it, looking at what an
 * earlier attempt left) run one at a time, as sinks were written for that. The streams it hands out are not covered: each
 * belongs to one file and is only used by it.
 */
internal class LockedSink(private val inner: FileSink) : FileSink {
    private val lock = Any()

    override fun open(relPath: String): OutputStream = synchronized(lock) { inner.open(relPath) }
    override fun discard(relPath: String) = synchronized(lock) { inner.discard(relPath) }
    override fun commit(relPath: String): String = synchronized(lock) { inner.commit(relPath) }
    override fun partialLength(relPath: String, size: Long): Long = synchronized(lock) { inner.partialLength(relPath, size) }
    override fun readPartial(relPath: String): InputStream = synchronized(lock) { inner.readPartial(relPath) }
    override fun openResume(relPath: String, length: Long): OutputStream = synchronized(lock) { inner.openResume(relPath, length) }
    override fun suspend(relPath: String) = synchronized(lock) { inner.suspend(relPath) }
    override fun hasComplete(location: String, size: Long): Boolean = synchronized(lock) { inner.hasComplete(location, size) }
}
