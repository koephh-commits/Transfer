// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.core

/**
 * One line of the progress list of a batch: a single file, or (for an app and its game data) a whole group.
 *
 * Several files move at the same time, so every line carries its own progress ([done]), reported by the transfer
 * (see TransferListener.onLinesProgress), and the lines are not reached one after the other.
 */
data class BatchItem(
    val groupId: Int,
    /** Index of the file inside its group; -1 when the line is the whole group (an app, its OBB, its data). */
    val fileIndex: Int,
    val kind: GroupKind,
    val title: String,
    /** Set for app groups; with [icon] it draws the app's icon even when the app is not installed here. */
    val packageName: String?,
    /** Base64 PNG that came with the offer (see Meta.ICON). */
    val icon: String?,
    val size: Long,
    /** Where the first byte of this line sits among the bytes of the batch. */
    val start: Long,
    /** How many files the line stands for: 1 for a file, all of a group's files for an app / OBB / data line. */
    val fileCount: Int = 1,
    /** The user (on either phone) cancelled this line. Its bytes still pass in the batch's count, but they are not part of the work. */
    val cancelled: Boolean = false,
    /**
     * The user (on either phone) paused this line: its bytes stay where they are until somebody resumes it, while the
     * other files carry on. Not part of the line's identity: a batch tried again starts unpaused.
     */
    val paused: Boolean = false,
    /** How many bytes of this line are in, as the transfer last reported it; -1 = the transfer has not reached this line yet. */
    val done: Long = -1L
) {
    val key: String get() = "$groupId:$fileIndex"
    val end: Long get() = start + size

    /** The bytes of this line that are in (0 until it is reached). */
    val doneBytes: Long get() = done.coerceIn(0L, size)

    /** Every byte of this line is in. An empty file counts as in once the transfer has reached it. */
    val isComplete: Boolean get() = done >= 0 && done >= size

    /** 0..1 */
    val fraction: Float
        get() = if (size > 0) (doneBytes.toFloat() / size).coerceIn(0f, 1f) else if (isComplete) 1f else 0f
}

object BatchPlan {
    /**
     * The lines of a batch, in the order the bytes travel. Ordinary files are one line each (a batch of files is one
     * group on the wire, but the person wants to see every file); an app, its OBB and its data are one line per group.
     */
    fun items(groups: List<GroupOffer>): List<BatchItem> {
        val out = ArrayList<BatchItem>()
        var offset = 0L
        for (group in groups) {
            if (group.kind == GroupKind.FILE) {
                for ((index, file) in group.files.withIndex()) {
                    out.add(
                        BatchItem(
                            groupId = group.id,
                            fileIndex = index,
                            kind = group.kind,
                            title = file.relPath.substringAfterLast('/'),
                            packageName = null,
                            icon = null,
                            size = file.size,
                            start = offset,
                            fileCount = 1
                        )
                    )
                    offset += file.size
                }
            } else {
                val size = group.totalBytes
                out.add(
                    BatchItem(
                        groupId = group.id,
                        fileIndex = -1,
                        kind = group.kind,
                        // an app is shown by its real name, its data and OBB by "name — kind" (what the offer screen shows)
                        title = group.meta[Meta.LABEL]?.takeIf { it.isNotBlank() && group.kind == GroupKind.APP } ?: group.title,
                        packageName = group.meta[Meta.PACKAGE],
                        icon = group.meta[Meta.ICON],
                        size = size,
                        start = offset,
                        fileCount = group.files.size
                    )
                )
                offset += size
            }
        }
        return out
    }

    /** Total bytes of the batch. */
    fun totalBytes(items: List<BatchItem>): Long = items.lastOrNull()?.end ?: 0L

    /** The same lines in the same places (whatever was cancelled): the batch is being tried again, not a new one. */
    fun sameLayout(a: List<BatchItem>, b: List<BatchItem>): Boolean =
        a.size == b.size && a.indices.all {
            a[it].key == b[it].key && a[it].size == b[it].size && a[it].fileCount == b[it].fileCount &&
                a[it].title == b[it].title && a[it].packageName == b[it].packageName
        }

    /**
     * Marks the line that file [fileIndex] of group [groupId] belongs to as cancelled. Returns [items] itself when nothing
     * changed (an unknown file, or a line that is already marked).
     */
    fun withCancelled(items: List<BatchItem>, groupId: Int, fileIndex: Int): List<BatchItem> {
        val at = items.indexOfFirst { it.groupId == groupId && (it.fileIndex == fileIndex || it.fileIndex == -1) }
        if (at < 0 || items[at].cancelled) return items
        return items.toMutableList().also { it[at] = it[at].copy(cancelled = true) }
    }

    /** [items] with line [key] marked (or no longer marked) as cancelled. Same list when nothing changed. */
    fun withCancelledKey(items: List<BatchItem>, key: String, cancelled: Boolean): List<BatchItem> {
        val at = items.indexOfFirst { it.key == key }
        if (at < 0 || items[at].cancelled == cancelled) return items
        return items.toMutableList().also { it[at] = it[at].copy(cancelled = cancelled) }
    }

    /**
     * Marks the line that is exactly [groupId]/[fileIndex] ([fileIndex] -1 = the whole group, for an app or its data) as
     * paused or resumed. Returns [items] itself when nothing changed (an unknown line, or one already in that state).
     */
    fun withPaused(items: List<BatchItem>, groupId: Int, fileIndex: Int, paused: Boolean): List<BatchItem> {
        val at = items.indexOfFirst { it.groupId == groupId && it.fileIndex == fileIndex }
        if (at < 0 || items[at].paused == paused) return items
        return items.toMutableList().also { it[at] = it[at].copy(paused = paused) }
    }

    /** [items] with line [key] marked (or no longer marked) as paused. Same list when nothing changed. */
    fun withPausedKey(items: List<BatchItem>, key: String, paused: Boolean): List<BatchItem> {
        val at = items.indexOfFirst { it.key == key }
        if (at < 0 || items[at].paused == paused) return items
        return items.toMutableList().also { it[at] = it[at].copy(paused = paused) }
    }

    /** Nothing paused any more: a round that starts over (after a break) holds nothing. Same list when nothing was paused. */
    fun withoutPaused(items: List<BatchItem>): List<BatchItem> =
        if (items.none { it.paused }) items else items.map { if (it.paused) it.copy(paused = false) else it }

    /**
     * The work that is left to do, as the person sees it. A cancelled line is not part of the total, nor of what is done,
     * nor of the files in.
     */
    class Live(val totalBytes: Long, val doneBytes: Long, val finished: Int, val count: Int) {
        val fraction: Float get() = if (totalBytes > 0) (doneBytes.toFloat() / totalBytes).coerceIn(0f, 1f) else 0f
    }

    fun live(items: List<BatchItem>): Live {
        var total = 0L
        var done = 0L
        var finished = 0
        var count = 0
        for (item in items) {
            if (item.cancelled) continue
            count++
            total += item.size
            done += item.doneBytes
            if (item.isComplete) finished++
        }
        return Live(total, done, finished, count)
    }

    /**
     * [items] with the progress [lines] the transfer reported (each line's own number of bytes that are in). Returns
     * [items] itself when nothing changed.
     */
    fun withProgress(items: List<BatchItem>, lines: List<LineProgress>): List<BatchItem> {
        if (lines.isEmpty()) return items
        var out: MutableList<BatchItem>? = null
        for (l in lines) {
            val list = out ?: items
            var at = l.line
            if (at !in list.indices || list[at].groupId != l.groupId || list[at].fileIndex != l.fileIndex) {
                at = list.indexOfFirst { it.groupId == l.groupId && it.fileIndex == l.fileIndex }
                if (at < 0) continue
            }
            if (list[at].done == l.doneBytes) continue
            val target = out ?: items.toMutableList().also { out = it }
            target[at] = target[at].copy(done = l.doneBytes)
        }
        return out ?: items
    }

    /** Where the list should follow the transfer: the first line that is neither in nor cancelled (the last line when all are). */
    fun firstOpen(items: List<BatchItem>): Int {
        val at = items.indexOfFirst { !it.cancelled && !it.isComplete }
        return if (at >= 0) at else (items.size - 1).coerceAtLeast(0)
    }

    /**
     * Is the whole batch waiting? Every line that still has work to do is paused, so nothing moves until somebody resumes
     * one. (While any other line is not paused it keeps moving: a paused file does not hold the rest.)
     */
    fun holding(items: List<BatchItem>): Boolean {
        var open = false
        for (item in items) {
            if (item.cancelled || item.isComplete) continue
            if (!item.paused) return false
            open = true
        }
        return open
    }
}
