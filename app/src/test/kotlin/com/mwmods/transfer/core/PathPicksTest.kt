// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.core

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PathPicksTest {
    private fun p(vararg parts: String) = File.separator + parts.joinToString(File.separator)

    @Test
    fun aTickedFolderCoversItself() {
        val dir = p("sdcard", "DCIM")
        assertEquals(dir, PathPicks.folderCovering(dir, setOf(dir)))
    }

    @Test
    fun aTickedParentCoversTheFoldersBelowIt() {
        val parent = p("sdcard", "DCIM")
        assertEquals(parent, PathPicks.folderCovering(p("sdcard", "DCIM", "Camera", "2026"), setOf(parent, p("x"))))
    }

    @Test
    fun theNearestTickedParentIsTheOneReported() {
        val outer = p("sdcard")
        val inner = p("sdcard", "DCIM")
        assertEquals(inner, PathPicks.folderCovering(p("sdcard", "DCIM", "Camera"), setOf(outer, inner)))
    }

    @Test
    fun aSiblingWithTheSamePrefixIsNotCovered() {
        // "/sdcard/DCIM2" is not inside "/sdcard/DCIM"
        assertNull(PathPicks.folderCovering(p("sdcard", "DCIM2"), setOf(p("sdcard", "DCIM"))))
    }

    @Test
    fun nothingTickedCoversNothing() {
        assertNull(PathPicks.folderCovering(p("sdcard", "DCIM"), emptySet()))
    }

    @Test
    fun withoutCoveredDropsWhatIsInsideATickedFolderAndKeepsTheOrder() {
        val folder = p("sdcard", "Trip")
        val picks = listOf(
            p("sdcard", "a.txt"),
            p("sdcard", "Trip", "1.jpg"),
            folder,
            p("sdcard", "Trip", "day2", "2.jpg"),
            p("sdcard", "Trip2", "3.jpg")
        )
        assertEquals(
            listOf(p("sdcard", "a.txt"), folder, p("sdcard", "Trip2", "3.jpg")),
            PathPicks.withoutCovered(picks)
        )
    }

    @Test
    fun withoutCoveredKeepsEverythingWhenNothingIsNested() {
        val picks = listOf(p("a", "1"), p("a", "2"), p("b"))
        assertEquals(picks, PathPicks.withoutCovered(picks))
    }

    @Test
    fun withoutCoveredHandlesSmallInputs() {
        assertEquals(emptyList<String>(), PathPicks.withoutCovered(emptyList()))
        assertEquals(listOf(p("a")), PathPicks.withoutCovered(listOf(p("a"))))
    }
}
