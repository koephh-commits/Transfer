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
    val category: ReceiveCategory = ReceiveFolders.categoryOfTargetPath(relPath),
    val isFolder: Boolean = false,
    /** For a folder: how many files it holds, at any depth. */
    val fileCount: Int = 0
) {
    val name: String get() = relPath.substringAfterLast('/')

    /** Folder shown under the name: only for files that came inside a sent folder ("Files/Trip/a.jpg" -> "Trip"). */
    val folder: String
        get() {
            val inner = relPath.substringAfter('/', "").substringBeforeLast('/', "")
            return inner
        }
}

/** Where things are inside the app folder. Its type folders (Apps, Videos, ...) are not shown as folders. */
object LibraryPaths {
    private val typeDirs = ReceiveCategory.values().map { it.dir }.toSet()

    fun isTypeDir(path: String): Boolean = path in typeDirs

    /** The library folder that [path] lies in directly; "" when it lies in none. */
    fun containerOf(path: String): String {
        val parent = path.substringBeforeLast('/', "")
        return if (isTypeDir(parent)) "" else parent
    }

    fun isInside(path: String, folder: String): Boolean = path.startsWith("$folder/")

    /** Every directory that has one of [paths] somewhere inside it. */
    fun directoriesOf(paths: Collection<String>): Set<String> {
        val out = HashSet<String>()
        for (path in paths) {
            var dir = path.substringBeforeLast('/', "")
            while (dir.isNotEmpty() && out.add(dir)) dir = dir.substringBeforeLast('/', "")
        }
        return out
    }

    /**
     * Android's file index lists directories beside the files (no size, no type). The disk has the last word; when it
     * cannot be seen, a row with no type is a directory. A row with something inside it always is one.
     */
    fun isDirectoryRow(hasChildren: Boolean, dirOnDisk: Boolean, fileOnDisk: Boolean, mimeType: String?): Boolean = when {
        hasChildren || dirOnDisk -> true
        fileOnDisk -> false
        else -> mimeType.isNullOrEmpty() || mimeType == "vnd.android.document/directory"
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

/** [entries] are the received files, plus (with [LibraryEntry.isFolder]) directories that may hold nothing. */
class LibraryIndex(entries: List<LibraryEntry>) {
    private val newestFirst =
        compareByDescending<LibraryEntry> { it.modified }.thenBy { it.name.lowercase() }.thenBy { it.relPath }

    /** The files. Newest first; ties broken by name so the order is stable between refreshes. */
    val all: List<LibraryEntry> = entries.filterNot { it.isFolder }.sortedWith(newestFirst)

    /** Every folder at any depth: the ones that hold files (with their totals) and the empty ones. Newest first. */
    val allFolders: List<LibraryEntry> = buildFolders(entries.filter { it.isFolder })

    private class Totals {
        var files = 0
        var bytes = 0L
        var modified = 0L
    }

    private fun buildFolders(listed: List<LibraryEntry>): List<LibraryEntry> {
        val totals = HashMap<String, Totals>()
        for (file in all) {
            var dir = LibraryPaths.containerOf(file.relPath)
            while (dir.isNotEmpty()) {
                val t = totals.getOrPut(dir) { Totals() }
                t.files++
                t.bytes += file.size
                t.modified = maxOf(t.modified, file.modified)
                dir = LibraryPaths.containerOf(dir)
            }
        }
        for (empty in listed) {
            var dir = if (LibraryPaths.isTypeDir(empty.relPath)) "" else empty.relPath
            while (dir.isNotEmpty()) {
                val t = totals.getOrPut(dir) { Totals() }
                if (t.files == 0) t.modified = maxOf(t.modified, empty.modified)
                dir = LibraryPaths.containerOf(dir)
            }
        }
        return totals.map { (path, t) ->
            LibraryEntry(path, t.bytes, t.modified, ReceiveCategory.FILES, isFolder = true, fileCount = t.files)
        }.sortedWith(newestFirst)
    }

    /** The folders directly inside [parent]; "" = the ones at the top of the library. */
    fun folders(parent: String = ""): List<LibraryEntry> =
        allFolders.filter { LibraryPaths.containerOf(it.relPath) == parent }

    /** The files directly inside [parent]; "" = the ones that are in no folder. */
    fun files(parent: String = ""): List<LibraryEntry> =
        all.filter { LibraryPaths.containerOf(it.relPath) == parent }

    /** The files inside [folder], at any depth. */
    fun under(folder: String): List<LibraryEntry> = all.filter { LibraryPaths.isInside(it.relPath, folder) }

    fun folder(path: String): LibraryEntry? = allFolders.firstOrNull { it.relPath == path }

    /** [entries] with every folder replaced by the files inside it; no file twice. */
    fun expand(entries: List<LibraryEntry>): List<LibraryEntry> =
        entries.flatMap { if (it.isFolder) under(it.relPath) else listOf(it) }.distinctBy { it.relPath }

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
