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
 * The files of ONE batch round that were cancelled. Files are numbered in the order they move; a file that has
 * ended (done, failed, skipped) is "frozen" and cannot be cancelled any more. Thread-safe: the user cancels from
 * another thread than the one that moves the bytes.
 */
internal class CancelBook(chosen: List<GroupOffer>) {
    enum class Request { NEW, ALREADY, TOO_LATE, UNKNOWN }

    private val lock = Any()
    private val ordinals = HashMap<Long, Int>()
    private val cancelled = HashSet<Long>()

    /** Cancelled here, the other phone has not been told yet. */
    private val untold = ArrayList<Long>()

    /** The highest file number that has ended. */
    private var frozen = -1

    init {
        var n = 0
        for (group in chosen) for (index in group.files.indices) ordinals[slotOf(group.id, index)] = n++
    }

    /** The user cancelled [slot] on this phone. */
    fun request(slot: Long): Request = synchronized(lock) {
        val ordinal = ordinals[slot] ?: return Request.UNKNOWN
        if (slot in cancelled) return Request.ALREADY
        if (ordinal <= frozen) return Request.TOO_LATE
        cancelled.add(slot)
        untold.add(slot)
        Request.NEW
    }

    /** The other phone says it cancelled [slot]. true = new here (the other phone knows already, so it is not told back). */
    fun learned(slot: Long): Boolean = synchronized(lock) {
        val ordinal = ordinals[slot] ?: return false
        if (slot in cancelled || ordinal <= frozen) return false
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
        freezeLocked(slot)
        true
    }

    /** [slot] ended some other way (skipped, dropped, failed). */
    fun finish(slot: Long) = synchronized(lock) { freezeLocked(slot) }

    private fun freezeLocked(slot: Long) {
        val ordinal = ordinals[slot] ?: return
        if (ordinal > frozen) frozen = ordinal
    }
}
