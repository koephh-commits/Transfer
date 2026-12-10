// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.core

import java.util.Locale

/*
 * The rules of the music tab of the send screen that need no Android: how a file name is normalised for the search, and
 * which audio files are left out of the list (voice notes of chat apps, ringtones). Same behaviour as the audio browser
 * of Vid2Audio (AudioMediaStoreQuery.normalizeForSearch / matchesQuery and AudioExclusionRules).
 */

object AudioSearch {
    /**
     * Only for matching, never shown: lower case, no tashkeel and no tatweel, the forms of alef (أ إ آ ٱ) become ا,
     * ى becomes ي, ة becomes ه, and Arabic-Indic and Persian digits become Latin ones. So "اغنية" finds "أغنية", and
     * "2" finds "٢".
     */
    fun normalize(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input) {
            val mapped: Char = when {
                ch == 'أ' || ch == 'إ' || ch == 'آ' || ch == 'ٱ' -> 'ا'
                ch == 'ى' -> 'ي'
                ch == 'ة' -> 'ه'
                ch in 'ً'..'ٟ' || ch == 'ٰ' || ch == 'ـ' -> continue
                ch in '٠'..'٩' -> '0' + (ch - '٠')
                ch in '۰'..'۹' -> '0' + (ch - '۰')
                else -> Character.toLowerCase(ch)
            }
            sb.append(mapped)
        }
        return sb.toString().trim()
    }

    /**
     * [searchKey] is a file name already normalised; every word of [normalizedQuery] has to be in it, in any order, so
     * "عمرو دياب" finds "دياب - عمرو".
     */
    fun matches(searchKey: String, normalizedQuery: String): Boolean {
        if (normalizedQuery.isEmpty()) return true
        return normalizedQuery.split(' ').all { token -> token.isEmpty() || searchKey.contains(token) }
    }
}

/**
 * The audio files that are not music and flood the list: voice notes of WhatsApp and the like, and system sounds.
 * Applied to the music tab only.
 */
object AudioExclusion {
    /** A file in a folder whose name contains one of these is hidden (any case); also covers modded copies such as GBWhatsApp. */
    private val FOLDER_SUBSTRINGS = listOf(
        "whatsapp",
        "telegram",
        "viber",
        "com.facebook.orca",
        "org.thoughtcrime.securesms",
        "com.snapchat",
        "com.imo.android",
        "com.skype"
    )

    /** Folder names that must match completely: short generic names that would also be the name of a normal music folder. */
    private val FOLDER_EXACT_NAMES = setOf(
        "ringtones", "ringtone",
        "notifications", "notification",
        "alarms", "alarm",
        "messenger", "signal", "imo", "snapchat", "skype"
    )

    /** WhatsApp names even when moved out of its folder: PTT-20240115-WA0007.opus, AUD-20240115-WA0003.mp3, "WhatsApp Ptt ...". */
    private val WHATSAPP_FILE_NAME = Regex(
        "^((ptt|aud)-\\d{8}-wa\\d+|whatsapp (ptt|audio) )",
        RegexOption.IGNORE_CASE
    )

    /** [folderPath] is relative to the storage root ("Music/Rock"), empty for the root itself. */
    fun isHidden(folderPath: String, displayName: String): Boolean =
        isHiddenFolder(folderPath) || WHATSAPP_FILE_NAME.containsMatchIn(displayName)

    /** True when the folder, or one of the folders above it, is excluded. */
    fun isHiddenFolder(folderPath: String): Boolean {
        if (folderPath.isEmpty()) return false
        for (segment in folderPath.split('/')) {
            if (segment.isEmpty()) continue
            val s = segment.lowercase(Locale.ROOT)
            if (s in FOLDER_EXACT_NAMES) return true
            if (FOLDER_SUBSTRINGS.any { s.contains(it) }) return true
        }
        return false
    }
}
