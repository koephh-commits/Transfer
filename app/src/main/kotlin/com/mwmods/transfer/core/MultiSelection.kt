// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.core

/**
 * The items ticked in a multi-select mode, in the order they were chosen, plus the anchor of a range selection.
 * Same logic as the Library of WardTube. It is used by the library (items are [LibraryEntry]s), by the photo and
 * video browsers (items are content Uris) and by the file browser (items are absolute paths): the caller says how an
 * item is identified with [keyOf].
 *
 * Immutable: every change returns a new [MultiSelection] (or `this` when nothing changed), so Compose can keep it in
 * a `mutableStateOf` and redraw only when it really changed. Nothing here touches Android.
 *
 * The items themselves are kept, not only their keys: a ticked item must stay ticked while the search, the tab or
 * the folder on screen hides it for a moment.
 */
class MultiSelection<T> private constructor(
    private val keyOf: (T) -> String,
    private val chosen: Map<String, T>,
    /**
     * Anchor of a range: the last item the user ticked (by a tap, or as the end of an earlier range). The next long
     * press ticks everything between the anchor and the pressed item. Cleared when the anchor is unticked.
     */
    private val anchor: String?
) {
    constructor(keyOf: (T) -> String) : this(keyOf, emptyMap(), null)

    val count: Int get() = chosen.size

    val isEmpty: Boolean get() = chosen.isEmpty()

    fun isSelected(item: T): Boolean = chosen.containsKey(keyOf(item))

    /** The ticked items, in the order they were ticked. */
    fun entries(): List<T> = chosen.values.toList()

    /** Ticks or unticks one item; an item that becomes ticked becomes the anchor of the next range. */
    fun toggle(item: T): MultiSelection<T> {
        val key = keyOf(item)
        val next = LinkedHashMap<String, T>(chosen)
        return if (next.remove(key) != null) {
            MultiSelection(keyOf, next, if (anchor == key) null else anchor)
        } else {
            next[key] = item
            MultiSelection(keyOf, next, key)
        }
    }

    /**
     * Ticks every item between the anchor and [target] (both included) in [visible], the items on screen in display
     * order, without unticking anything; [target] then becomes the anchor, so ranges can follow one another.
     * With no anchor among [visible] (nothing ticked yet, or the anchor is hidden by the search, the tab or the
     * folder) only [target] is ticked, and it becomes the anchor.
     */
    fun selectRange(visible: List<T>, target: T): MultiSelection<T> {
        val targetKey = keyOf(target)
        val targetIndex = visible.indexOfFirst { keyOf(it) == targetKey }
        if (targetIndex < 0) return this

        val anchorIndex = if (anchor == null) -1 else visible.indexOfFirst { keyOf(it) == anchor }
        if (anchorIndex < 0) {
            return if (chosen.containsKey(targetKey)) MultiSelection(keyOf, chosen, targetKey) else toggle(target)
        }

        val next = LinkedHashMap<String, T>(chosen)
        for (i in minOf(anchorIndex, targetIndex)..maxOf(anchorIndex, targetIndex)) {
            val item = visible[i]
            next[keyOf(item)] = item
        }
        return MultiSelection(keyOf, next, targetKey)
    }

    /** True when [visible] is not empty and every item in it is ticked. */
    fun allSelected(visible: List<T>): Boolean =
        visible.isNotEmpty() && visible.all { chosen.containsKey(keyOf(it)) }

    /** Ticks every item in [visible] (earlier ticks stay, also those hidden by the search, the tab or the folder). */
    fun selectAll(visible: List<T>): MultiSelection<T> {
        if (visible.isEmpty()) return this
        val next = LinkedHashMap<String, T>(chosen)
        for (item in visible) next[keyOf(item)] = item
        return MultiSelection(keyOf, next, anchor)
    }

    /** Unticks every item in [visible]; ticks hidden by the search, the tab or the folder stay. */
    fun deselectAll(visible: List<T>): MultiSelection<T> {
        val next = LinkedHashMap<String, T>(chosen)
        for (item in visible) next.remove(keyOf(item))
        if (next.size == chosen.size) return this
        return MultiSelection(keyOf, next, if (anchor != null && next.containsKey(anchor)) anchor else null)
    }

    /** Keeps only the items whose key is in [existing] (the others were deleted elsewhere). Returns `this` when none was dropped. */
    fun retainOnly(existing: Set<String>): MultiSelection<T> {
        val next = LinkedHashMap<String, T>(chosen)
        next.keys.retainAll(existing)
        if (next.size == chosen.size) return this
        return MultiSelection(keyOf, next, if (anchor != null && next.containsKey(anchor)) anchor else null)
    }

    companion object {
        /**
         * A selection that already holds [items] (in that order), with no anchor. The browsers use it to start from
         * what the send screen already holds when the user comes back to them.
         */
        fun <T> of(keyOf: (T) -> String, items: Collection<T>): MultiSelection<T> {
            val map = LinkedHashMap<String, T>()
            for (item in items) map[keyOf(item)] = item
            return MultiSelection(keyOf, map, null)
        }
    }
}
