// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioRulesTest {
    private fun matches(name: String, query: String) =
        AudioSearch.matches(AudioSearch.normalize(name), AudioSearch.normalize(query))

    @Test
    fun normaliseUnifiesAlefYaaTaaAndDigits() {
        assertEquals("اغنيه", AudioSearch.normalize("أُغْنِيَة"))
        assertEquals("علي", AudioSearch.normalize("على"))
        assertEquals("يا", AudioSearch.normalize("يـا"))
        assertEquals("2", AudioSearch.normalize("٢"))
        assertEquals("7", AudioSearch.normalize("۷"))
        assertEquals("song", AudioSearch.normalize("  SonG "))
    }

    @Test
    fun searchFindsAnyFormOfTheLetters() {
        assertTrue(matches("أغنية جديدة.mp3", "اغنيه"))
        assertTrue(matches("موسيقى هادئة.m4a", "موسيقي"))
        assertTrue(matches("Track ٢.mp3", "track 2"))
        assertFalse(matches("أغنية جديدة.mp3", "قديمة"))
    }

    @Test
    fun searchTakesTheWordsInAnyOrder() {
        assertTrue(matches("دياب - عمرو.mp3", "عمرو دياب"))
        assertFalse(matches("دياب - علي.mp3", "عمرو دياب"))
    }

    @Test
    fun emptyQueryMatchesEverything() {
        assertTrue(AudioSearch.matches("anything", ""))
        assertTrue(AudioSearch.matches("anything", "  ".trim()))
    }

    @Test
    fun voiceNotesOfChatAppsAreHiddenByFolder() {
        assertTrue(AudioExclusion.isHidden("WhatsApp/Media/WhatsApp Voice Notes/202401", "PTT-20240115-WA0007.opus"))
        assertTrue(AudioExclusion.isHidden("Android/media/com.whatsapp/WhatsApp/Media", "x.opus"))
        assertTrue(AudioExclusion.isHidden("Telegram/Telegram Audio", "song.mp3"))
        assertTrue(AudioExclusion.isHidden("GBWhatsApp/Media", "x.mp3"))
    }

    @Test
    fun voiceNotesAreHiddenByNameEvenInAnOrdinaryFolder() {
        assertTrue(AudioExclusion.isHidden("Music", "PTT-20240115-WA0007.opus"))
        assertTrue(AudioExclusion.isHidden("Download", "AUD-20240115-WA0003.mp3"))
        assertTrue(AudioExclusion.isHidden("Download", "WhatsApp Ptt 2024-01-15 at 10.00.opus"))
    }

    @Test
    fun systemSoundsAreHiddenOnlyByTheWholeFolderName() {
        assertTrue(AudioExclusion.isHidden("Ringtones", "a.mp3"))
        assertTrue(AudioExclusion.isHidden("Notifications", "a.mp3"))
        assertTrue(AudioExclusion.isHidden("Music/Alarms", "a.mp3"))
        // a music folder that only contains such a word is kept
        assertFalse(AudioExclusion.isHidden("Music/My Ringtones Collection", "a.mp3"))
        assertFalse(AudioExclusion.isHidden("Music/Signal Hill", "a.mp3"))
    }

    @Test
    fun ordinaryMusicIsKept() {
        assertFalse(AudioExclusion.isHidden("", "song.mp3"))
        assertFalse(AudioExclusion.isHidden("Music/Rock", "song.mp3"))
        assertFalse(AudioExclusion.isHidden("Download/Transfer/Audio", "song.mp3"))
        assertFalse(AudioExclusion.isHiddenFolder(""))
    }
}
