// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.core

/** Why the user is still asked although "receive by itself" is on. */
enum class AskWhy {
    /** Apps and game data always need the user's word unless the setting says otherwise. */
    APPS,

    /** What is offered may not fit on this phone: the user decides what to take. */
    SPACE,

    /** Nothing of the offer can be received on this Android version: the usual screen explains it. */
    NOTHING_SUPPORTED
}

/**
 * The answer to one offer: [accepted] are received without asking; [ask] is what the user still has to decide on the
 * usual screen (empty = the user is not asked at all). [why] says what made [ask] non-empty (null when receiving by
 * itself is off, or when nobody has to be asked).
 */
class AutoDecision(val accepted: List<Int>, val ask: List<GroupOffer>, val why: AskWhy? = null)

/**
 * "Receive by itself": the offers of the other phone are accepted without a screen to tap, within limits that keep the
 * phone safe. A connection only exists because someone scanned the QR code, so the code is what authorises it; these
 * rules only decide what is still worth a question.
 */
object AutoAccept {
    /** Free space that must be left over after what is offered, so that a nearly full phone never gets stuck half way. */
    const val SPARE_BYTES = 150L * 1024 * 1024

    /** Apps and game data change other apps on the phone, so they are kept apart from plain files. */
    fun isAppKind(kind: GroupKind): Boolean = kind != GroupKind.FILE

    /**
     * @param canReceive false for what this Android version cannot take (game data on Android 13+)
     * @param freeBytes free space on this phone, or a negative number when it is not known
     */
    fun decide(
        offers: List<GroupOffer>,
        enabled: Boolean,
        includeApps: Boolean,
        canReceive: (GroupOffer) -> Boolean,
        freeBytes: Long
    ): AutoDecision {
        if (!enabled) return AutoDecision(emptyList(), offers)

        val usable = offers.filter(canReceive)
        if (usable.isEmpty()) return AutoDecision(emptyList(), offers, AskWhy.NOTHING_SUPPORTED)

        val needed = usable.sumOf { it.totalBytes }
        if (freeBytes >= 0 && needed + SPARE_BYTES > freeBytes) return AutoDecision(emptyList(), offers, AskWhy.SPACE)

        val apps = usable.filter { isAppKind(it.kind) }
        if (includeApps || apps.isEmpty()) return AutoDecision(usable.map { it.id }, emptyList())
        return AutoDecision(usable.filter { !isAppKind(it.kind) }.map { it.id }, apps, AskWhy.APPS)
    }
}
