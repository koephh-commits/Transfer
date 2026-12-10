// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.core

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ReceiveFoldersTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun categoryFollowsTheExtensionIgnoringCase() {
        assertEquals(ReceiveCategory.APPS, ReceiveFolders.categoryOf("Game.APK"))
        assertEquals(ReceiveCategory.VIDEOS, ReceiveFolders.categoryOf("clip.mp4"))
        assertEquals(ReceiveCategory.AUDIO, ReceiveFolders.categoryOf("song.MP3"))
        assertEquals(ReceiveCategory.IMAGES, ReceiveFolders.categoryOf("photo.JPEG"))
    }

    @Test
    fun unknownOrMissingExtensionGoesToFiles() {
        assertEquals(ReceiveCategory.FILES, ReceiveFolders.categoryOf("notes.xyz"))
        assertEquals(ReceiveCategory.FILES, ReceiveFolders.categoryOf("README"))
        assertEquals(ReceiveCategory.FILES, ReceiveFolders.categoryOf("trailing."))
        assertEquals(ReceiveCategory.FILES, ReceiveFolders.categoryOf("data.zip"))
    }

    @Test
    fun sentFoldersStayTogetherUnderFiles() {
        assertEquals("Images/photo.jpg", ReceiveFolders.targetPath("photo.jpg"))
        assertEquals("Files/Trip/photo.jpg", ReceiveFolders.targetPath("Trip/photo.jpg"))
    }

    @Test
    fun categoryOfTargetPathIsTheReverseOfTargetPath() {
        for (name in listOf("a.apk", "b.mp4", "c.mp3", "d.jpg", "e.zip", "Trip/f.jpg")) {
            val path = ReceiveFolders.targetPath(name)
            val expected = if (name.contains('/')) ReceiveCategory.FILES else ReceiveFolders.categoryOf(name)
            assertEquals(expected, ReceiveFolders.categoryOfTargetPath(path))
        }
        assertEquals(ReceiveCategory.FILES, ReceiveFolders.categoryOfTargetPath("stray.txt"))
        assertEquals(ReceiveCategory.AUDIO, ReceiveFolders.categoryOfTargetPath("stray.mp3"))   // flat file from an older version
        assertEquals(ReceiveCategory.FILES, ReceiveFolders.categoryOfTargetPath("Unknown/x.mp4"))
        assertEquals(ReceiveCategory.AUDIO, ReceiveFolders.categoryOfTargetPath("/Audio/x.mp3"))
    }

    @Test
    fun sinkWritesIntoTheTypeFolders() {
        val root = tmp.newFolder("out")
        val sink = CategorizedSink(JavaFileSink(root))
        sink.open("clip.mp4").use { it.write(1) }
        sink.open("notes.xyz").use { it.write(2) }
        sink.open("Trip/a.jpg").use { it.write(3) }
        assertTrue(File(root, "Videos/clip.mp4").isFile)
        assertTrue(File(root, "Files/notes.xyz").isFile)
        assertTrue(File(root, "Files/Trip/a.jpg").isFile)
    }

    @Test
    fun discardRemovesTheFileFromItsTypeFolder() {
        val root = tmp.newFolder("out2")
        val sink = CategorizedSink(JavaFileSink(root))
        sink.open("song.mp3").use { it.write(1) }
        sink.discard("song.mp3")
        assertFalse(File(root, "Audio/song.mp3").exists())
    }
}
