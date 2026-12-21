// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.core

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Something that can hold one line of the batch it is moving and let it go again (the sender and the receiver both can). */
interface FilePauser {
    /**
     * Pauses ([paused] = true) or resumes one line of the batch that is moving right now. A line is a file, or, with
     * [fileIndex] = -1, a whole group (an app, its OBB, its data). The batch moves one file at a time, so while the file
     * that is moving is paused nothing else moves either; a paused file that has not started holds the batch when its
     * turn comes. Safe to call from any thread, never blocks.
     *
     * true = the line is now in that state (or already was); false = it cannot be paused (it already ended, was
     * cancelled, or is not in this batch); null = the round has no list of files yet (or is over), so nothing could be done.
     */
    fun pauseFile(groupId: Int, fileIndex: Int, paused: Boolean): Boolean?
}

/** What the screen drives while a batch moves, on either phone. */
interface RoundControl : FileCanceller, FilePauser

/**
 * Which lines of ONE batch round are paused, on this phone. The sender holds the stream, so its state is the one that
 * counts: whatever the receiver asks for is applied there and answered with a notice of the state it ended up in
 * ([learned] with echo = true). The receiver only follows ([learned] with echo = false), apart from showing a tap at once.
 *
 * Thread-safe: the user taps on another thread than the one that moves the bytes, and that one waits on [await] while
 * a line is held.
 */
internal class PauseBook {
    /** [paused] = the line is now paused (false = it was resumed). */
    class Change(val slot: Long, val paused: Boolean)

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val paused = HashSet<Long>()

    /** Changes made here that the other phone has not been told yet, oldest first. */
    private val untold = ArrayList<Change>()
    private var version = 0L

    /** The user paused or resumed [slot] on this phone. true = that was a change (the other phone will be told). */
    fun set(slot: Long, pause: Boolean): Boolean = lock.withLock {
        if (!apply(slot, pause)) return false
        untold.add(Change(slot, pause))
        true
    }

    /**
     * The other phone says [slot] is now paused / resumed. true = that was a change here. With [echo] the answer goes
     * back to it (the sender does that, so that both phones end in the sender's state when both tap at once).
     */
    fun learned(slot: Long, pause: Boolean, echo: Boolean): Boolean = lock.withLock {
        if (!apply(slot, pause)) return false
        if (echo) untold.add(Change(slot, pause))
        true
    }

    /** Tells the other phone the state of [slot] without changing anything here (a request that came too late to apply). */
    fun say(slot: Long, pause: Boolean) = lock.withLock {
        untold.add(Change(slot, pause))
        version++
        changed.signalAll()
    }

    private fun apply(slot: Long, pause: Boolean): Boolean {
        val did = if (pause) paused.add(slot) else paused.remove(slot)
        if (did) {
            version++
            changed.signalAll()
        }
        return did
    }

    /** A line is paused if it is paused itself or the group it belongs to is ([fileIndex] -1 = the whole group). */
    fun isPaused(groupId: Int, fileIndex: Int): Boolean = lock.withLock {
        if (paused.isEmpty()) return false
        slotOf(groupId, fileIndex) in paused || (fileIndex >= 0 && slotOf(groupId, -1) in paused)
    }

    fun anyPaused(): Boolean = lock.withLock { paused.isNotEmpty() }

    /** What was paused / resumed here since the last call and the other phone does not know yet. At most [max] at a time. */
    fun takeUntold(max: Int = 1000): List<Change> = lock.withLock {
        if (untold.isEmpty()) return emptyList()
        val n = minOf(max, untold.size)
        val list = ArrayList(untold.subList(0, n))
        untold.subList(0, n).clear()
        list
    }

    fun hasUntold(): Boolean = lock.withLock { untold.isNotEmpty() }

    /** Something changed (or [nudge] was called) since the number [seen] was read. */
    fun version(): Long = lock.withLock { version }

    /** Wakes whoever waits in [await] without changing anything (a cancel, say). */
    fun nudge() = lock.withLock {
        version++
        changed.signalAll()
    }

    /** Waits for the next change, at most [maxMs]; returns the version to pass next time. */
    fun await(seen: Long, maxMs: Long): Long = lock.withLock {
        if (version == seen) changed.await(maxMs, TimeUnit.MILLISECONDS)
        version
    }
}
