// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryTest {
    private val entries = listOf(
        LibraryEntry("Videos/old.mp4", 100, 1_000),
        LibraryEntry("Videos/new.mp4", 300, 3_000),
        LibraryEntry("Audio/song.mp3", 50, 2_000),
        LibraryEntry("Apps/Game.apk", 900, 2_500),
        LibraryEntry("Files/Trip/a.jpg", 10, 500),
        LibraryEntry("Files/notes.txt", 5, 500)
    )
    private val index = LibraryIndex(entries)

    @Test
    fun categoryAndNameComeFromThePath() {
        val e = LibraryEntry("Files/Trip/a.jpg", 10, 0)
        assertEquals(ReceiveCategory.FILES, e.category)
        assertEquals("a.jpg", e.name)
        assertEquals("Trip", e.folder)
        assertEquals("", LibraryEntry("Videos/x.mp4", 1, 0).folder)
        assertEquals("", LibraryEntry("Files/notes.txt", 1, 0).folder)
        assertEquals("A/B", LibraryEntry("Files/A/B/c.bin", 1, 0).folder)
    }

    @Test
    fun allIsNewestFirstWithStableTies() {
        assertEquals(
            listOf("new.mp4", "Game.apk", "song.mp3", "old.mp4", "a.jpg", "notes.txt"),
            index.all.map { it.name }   // the 500 ms tie is broken by name
        )
    }

    @Test
    fun everyTabListsOnlyItsType() {
        assertEquals(6, index.count(LibraryTab.ALL))
        assertEquals(listOf("new.mp4", "old.mp4"), index.of(LibraryTab.VIDEOS).map { it.name })
        assertEquals(1, index.count(LibraryTab.APPS))
        assertEquals(1, index.count(LibraryTab.AUDIO))
        assertEquals(0, index.count(LibraryTab.IMAGES))
        assertEquals(2, index.count(LibraryTab.FILES))
        assertEquals(400L, index.bytes(LibraryTab.VIDEOS))
        assertEquals(
            index.count(LibraryTab.ALL),
            LibraryTab.values().filter { it != LibraryTab.ALL }.sumOf { index.count(it) }
        )
    }

    @Test
    fun groupedFollowsCategoryOrderAndSkipsEmptyGroups() {
        assertEquals(
            listOf(ReceiveCategory.APPS, ReceiveCategory.VIDEOS, ReceiveCategory.AUDIO, ReceiveCategory.FILES),
            index.grouped().map { it.first }
        )
        assertTrue(index.grouped().all { (c, items) -> items.all { it.category == c } })
    }

    @Test
    fun searchMatchesNameOrFolderIgnoringCase() {
        assertEquals(listOf("Game.apk"), index.search(LibraryTab.ALL, "GAME").map { it.name })
        assertEquals(listOf("a.jpg"), index.search(LibraryTab.ALL, "trip").map { it.name })
        assertEquals(emptyList<String>(), index.search(LibraryTab.VIDEOS, "song").map { it.name })
        assertEquals(6, index.search(LibraryTab.ALL, "  ").size)
    }

    @Test
    fun foldersAreBuiltFromTheFilesWithTheirTotals() {
        val nested = LibraryIndex(entries + LibraryEntry("Files/Trip/day2/b.jpg", 7, 900))
        val trip = nested.folders().single()
        assertEquals("Trip", trip.name)
        assertTrue(trip.isFolder)
        assertEquals(2, trip.fileCount)
        assertEquals(17L, trip.size)
        assertEquals(900L, trip.modified)
        assertEquals(listOf("day2"), nested.folders("Files/Trip").map { it.name })
        assertEquals(listOf("a.jpg"), nested.files("Files/Trip").map { it.name })
        assertEquals(5, nested.files().size)   // the loose ones
        assertEquals(listOf("b.jpg", "a.jpg"), nested.expand(listOf(trip)).map { it.name })
    }

    @Test
    fun aDirectoryIsNeverAFileAndTypeFoldersAreNotShown() {
        val listed = LibraryIndex(
            listOf(
                LibraryEntry("Files/Empty", 0, 100, isFolder = true),
                LibraryEntry("Videos", 0, 100, isFolder = true)
            )
        )
        assertTrue(listed.all.isEmpty())
        assertEquals(listOf("Files/Empty"), listed.allFolders.map { it.relPath })
        assertEquals(0, listed.allFolders.single().fileCount)
    }

    @Test
    fun directoryRowsAreTold() {
        assertTrue(LibraryPaths.isDirectoryRow(hasChildren = true, dirOnDisk = false, fileOnDisk = false, mimeType = null))
        assertTrue(LibraryPaths.isDirectoryRow(hasChildren = false, dirOnDisk = true, fileOnDisk = false, mimeType = null))
        assertTrue(LibraryPaths.isDirectoryRow(hasChildren = false, dirOnDisk = false, fileOnDisk = false, mimeType = null))
        assertFalse(LibraryPaths.isDirectoryRow(hasChildren = false, dirOnDisk = false, fileOnDisk = true, mimeType = null))
        assertFalse(LibraryPaths.isDirectoryRow(hasChildren = false, dirOnDisk = false, fileOnDisk = false, mimeType = "text/plain"))
    }

    @Test
    fun emptyLibraryIsFine() {
        val empty = LibraryIndex(emptyList())
        assertEquals(0, empty.count(LibraryTab.ALL))
        assertTrue(empty.grouped().isEmpty())
    }
}
