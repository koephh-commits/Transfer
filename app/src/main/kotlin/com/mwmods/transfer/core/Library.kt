// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.core

/**
 * One received file as the library shows it. [relPath] is the path inside the app's folder
 * ("Videos/clip.mp4", "Files/Trip/a.jpg"); [modified] is in milliseconds. Pure data: the Android side
 * fills it from MediaStore or from plain files, and everything below is plain Kotlin so it can be tested.
 */
data class LibraryEntry(
    val relPath: String,
    val size: Long,
    val modified: Long,
    val category: ReceiveCategory = ReceiveFolders.categoryOfTargetPath(relPath)
) {
    val name: String get() = relPath.substringAfterLast('/')

    /** Folder shown under the name: only for files that came inside a sent folder ("Files/Trip/a.jpg" -> "Trip"). */
    val folder: String
        get() {
            val inner = relPath.substringAfter('/', "").substringBeforeLast('/', "")
            return inner
        }
}

/** The library's tabs: "all" plus one per type, in the same order as [ReceiveCategory]. */
enum class LibraryTab(val category: ReceiveCategory?) {
    ALL(null),
    APPS(ReceiveCategory.APPS),
    VIDEOS(ReceiveCategory.VIDEOS),
    AUDIO(ReceiveCategory.AUDIO),
    IMAGES(ReceiveCategory.IMAGES),
    FILES(ReceiveCategory.FILES)
}

class LibraryIndex(entries: List<LibraryEntry>) {
    /** Newest first; ties broken by name so the order is stable between refreshes. */
    val all: List<LibraryEntry> = entries.sortedWith(
        compareByDescending<LibraryEntry> { it.modified }.thenBy { it.name.lowercase() }.thenBy { it.relPath }
    )

    fun of(tab: LibraryTab): List<LibraryEntry> =
        tab.category?.let { c -> all.filter { it.category == c } } ?: all

    fun count(tab: LibraryTab): Int = of(tab).size

    fun bytes(tab: LibraryTab): Long = of(tab).sumOf { it.size }

    /** The "all" tab: entries grouped under their type, groups in [ReceiveCategory] order, empty groups left out. */
    fun grouped(): List<Pair<ReceiveCategory, List<LibraryEntry>>> =
        ReceiveCategory.values().mapNotNull { c ->
            val items = all.filter { it.category == c }
            if (items.isEmpty()) null else c to items
        }

    /** Case-insensitive match on the name or the folder; blank query = everything. */
    fun search(tab: LibraryTab, query: String): List<LibraryEntry> {
        val q = query.trim().lowercase()
        val base = of(tab)
        return if (q.isEmpty()) base else base.filter { it.name.lowercase().contains(q) || it.folder.lowercase().contains(q) }
    }
}
