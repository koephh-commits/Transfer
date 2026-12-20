// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.core

/**
 * One line of the progress list of a batch: a single file, or (for an app and its game data) a whole group.
 *
 * A batch moves group after group and file after file, in order, and its progress is one running byte count.
 * So the progress of any line is that count minus where the line starts: nothing is needed from the transfer
 * itself, and the same arithmetic holds when a broken batch carries on (the bytes already there are counted first).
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
    val cancelled: Boolean = false
) {
    val key: String get() = "$groupId:$fileIndex"
    val end: Long get() = start + size

    /** How many bytes of this line are in when [batchDone] bytes of the batch are. */
    fun doneOf(batchDone: Long): Long = (batchDone - start).coerceIn(0L, size)

    /** Every byte of this line is in. An empty file counts as in as soon as the batch reaches it. */
    fun isComplete(batchDone: Long): Boolean = batchDone >= end

    /** 0..1 */
    fun fractionOf(batchDone: Long): Float =
        if (size > 0) (doneOf(batchDone).toFloat() / size).coerceIn(0f, 1f) else if (isComplete(batchDone)) 1f else 0f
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
     * The work that is left to do, as the person sees it. A cancelled line still lies in the batch's byte count (the
     * bytes pass by without travelling), but it is not part of the total, nor of what is done, nor of the files in.
     */
    class Live(val totalBytes: Long, val doneBytes: Long, val finished: Int, val count: Int) {
        val fraction: Float get() = if (totalBytes > 0) (doneBytes.toFloat() / totalBytes).coerceIn(0f, 1f) else 0f
    }

    fun live(items: List<BatchItem>, batchDone: Long): Live {
        var total = 0L
        var done = 0L
        var finished = 0
        var count = 0
        for (item in items) {
            if (item.cancelled) continue
            count++
            total += item.size
            done += item.doneOf(batchDone)
            if (item.isComplete(batchDone)) finished++
        }
        return Live(total, done, finished, count)
    }

    /**
     * How many lines at the front are complete when [done] bytes of the batch are in. The line at this index (if any)
     * is the one moving now. Lines are in byte order, so a binary search is enough even for thousands of files.
     */
    fun completedCount(items: List<BatchItem>, done: Long): Int {
        var low = 0
        var high = items.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (items[mid].end <= done) low = mid + 1 else high = mid
        }
        return low
    }
}
