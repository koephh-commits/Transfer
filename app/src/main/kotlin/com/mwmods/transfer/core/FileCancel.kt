// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.core

/** Something that can drop one file of the batch it is moving (the sender and the receiver both can). */
interface FileCanceller {
    /**
     * Cancels one file of the batch that is moving right now; the others carry on. Safe to call from any thread, never
     * blocks. true = the file is cancelled (now or before); false = it cannot be (it already ended, or is not in this
     * batch); null = the round has no list of files yet (or is over), so nothing could be done: ask again later.
     */
    fun cancelFile(groupId: Int, fileIndex: Int): Boolean?
}

internal fun slotOf(groupId: Int, fileIndex: Int): Long = (groupId.toLong() shl 32) or (fileIndex.toLong() and 0xFFFFFFFFL)

internal fun groupOfSlot(slot: Long): Int = (slot ushr 32).toInt()

internal fun fileOfSlot(slot: Long): Int = slot.toInt()

/**
 * The files of ONE batch round that were cancelled. A file that has ended (done, failed, skipped) is "ended" and cannot
 * be cancelled any more. Several files move at the same time, so there is no "everything up to here has ended": every file
 * is remembered on its own. Thread-safe: the user cancels from another thread than the ones that move the bytes.
 */
internal class CancelBook(chosen: List<GroupOffer>) {
    enum class Request { NEW, ALREADY, TOO_LATE, UNKNOWN }

    private val lock = Any()
    private val fileCount = HashMap<Int, Int>()
    private val endedInGroup = HashMap<Int, Int>()
    private val ended = HashSet<Long>()
    private val cancelled = HashSet<Long>()

    /** Cancelled here, the other phone has not been told yet. */
    private val untold = ArrayList<Long>()

    init {
        for (group in chosen) fileCount[group.id] = group.files.size
    }

    private fun known(groupId: Int, fileIndex: Int): Boolean = fileIndex >= 0 && fileIndex < (fileCount[groupId] ?: 0)

    /**
     * Is this line still worth pausing: part of the batch, not cancelled and not ended? [fileIndex] -1 is a whole group
     * (an app, its data): open while one of its files has not ended.
     */
    fun isOpen(groupId: Int, fileIndex: Int): Boolean = synchronized(lock) {
        if (fileIndex < 0) {
            val count = fileCount[groupId] ?: return false
            return count > 0 && (endedInGroup[groupId] ?: 0) < count
        }
        if (!known(groupId, fileIndex)) return false
        val slot = slotOf(groupId, fileIndex)
        slot !in cancelled && slot !in ended
    }

    /** The user cancelled [slot] on this phone. */
    fun request(slot: Long): Request = synchronized(lock) {
        if (!known(groupOfSlot(slot), fileOfSlot(slot))) return Request.UNKNOWN
        if (slot in cancelled) return Request.ALREADY
        if (slot in ended) return Request.TOO_LATE
        cancelled.add(slot)
        untold.add(slot)
        Request.NEW
    }

    /** The other phone says it cancelled [slot]. true = new here (the other phone knows already, so it is not told back). */
    fun learned(slot: Long): Boolean = synchronized(lock) {
        if (!known(groupOfSlot(slot), fileOfSlot(slot))) return false
        if (slot in cancelled || slot in ended) return false
        cancelled.add(slot)
        true
    }

    fun isCancelled(slot: Long): Boolean = synchronized(lock) { slot in cancelled }

    /**
     * What was cancelled here since the last call and the other phone does not know yet. At most [max] at a time: a
     * whole game's data can be thousands of files, and a pile of messages written in one go could fill the socket
     * while the other phone is writing too. The rest goes out with the next call.
     */
    fun takeUntold(max: Int = 1000): List<Long> = synchronized(lock) {
        if (untold.isEmpty()) return emptyList()
        val n = minOf(max, untold.size)
        val list = ArrayList(untold.subList(0, n))
        untold.subList(0, n).clear()
        list
    }

    /** [slot] is about to be completed: from now on it cannot be cancelled. false = it was cancelled in the last moment, drop it. */
    fun freeze(slot: Long): Boolean = synchronized(lock) {
        if (slot in cancelled) return false
        endLocked(slot)
        true
    }

    /** [slot] ended some other way (skipped, dropped, failed). */
    fun finish(slot: Long) = synchronized(lock) { endLocked(slot) }

    private fun endLocked(slot: Long) {
        val group = groupOfSlot(slot)
        if (!known(group, fileOfSlot(slot))) return
        if (ended.add(slot)) endedInGroup[group] = (endedInGroup[group] ?: 0) + 1
    }
}
