// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.core

import java.io.File

/**
 * Rules for ticked paths in the file browser, where a ticked folder stands for everything inside it.
 * Pure string work (no file system access), so it can be tested. [File.separatorChar] splits the paths.
 */
object PathPicks {
    private val sep = File.separatorChar

    /** Every proper parent of [path], nearest first ("/a/b/c" -> "/a/b", "/a"). The root itself is not included. */
    private fun parents(path: String): Sequence<String> = sequence {
        var cut = path.lastIndexOf(sep)
        while (cut > 0) {
            yield(path.substring(0, cut))
            cut = path.lastIndexOf(sep, cut - 1)
        }
    }

    /**
     * The ticked folder that already contains everything in [dir]: [dir] itself, or one of its parents, when it is
     * in [picks]; null when none is. A file or folder inside such a folder is sent with it and needs no tick of its own.
     */
    fun folderCovering(dir: String, picks: Set<String>): String? {
        if (picks.isEmpty()) return null
        if (dir in picks) return dir
        return parents(dir).firstOrNull { it in picks }
    }

    /**
     * [picks] without the paths that lie inside another ticked folder, in the same order. Ticking a folder after
     * some of its files were ticked makes those ticks redundant, and the count of ticked items should not show them.
     */
    fun withoutCovered(picks: Collection<String>): List<String> {
        if (picks.size < 2) return picks.toList()
        val set = picks.toHashSet()
        return picks.filter { path -> parents(path).none { it in set } }
    }
}
