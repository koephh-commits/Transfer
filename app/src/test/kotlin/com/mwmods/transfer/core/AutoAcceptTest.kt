// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoAcceptTest {
    private val mb = 1024L * 1024

    private fun offer(id: Int, kind: GroupKind, size: Long) = GroupOffer(
        id, kind, "g$id",
        if (kind == GroupKind.FILE) emptyMap() else mapOf(Meta.PACKAGE to "com.example.app$id"),
        listOf(FileEntry("f$id.bin", size))
    )

    private val everything: (GroupOffer) -> Boolean = { true }
    private val roomy = 100L * 1024 * mb

    @Test
    fun off_asks_about_everything() {
        val offers = listOf(offer(1, GroupKind.FILE, mb), offer(2, GroupKind.APP, mb))
        val d = AutoAccept.decide(offers, enabled = false, includeApps = true, canReceive = everything, freeBytes = roomy)
        assertTrue(d.accepted.isEmpty())
        assertEquals(offers, d.ask)
        assertNull(d.why)
    }

    @Test
    fun plain_files_are_accepted_without_a_question() {
        val offers = listOf(offer(1, GroupKind.FILE, mb), offer(3, GroupKind.FILE, 5 * mb))
        val d = AutoAccept.decide(offers, enabled = true, includeApps = false, canReceive = everything, freeBytes = roomy)
        assertEquals(listOf(1, 3), d.accepted)
        assertTrue(d.ask.isEmpty())
        assertNull(d.why)
    }

    @Test
    fun apps_and_game_data_still_ask_when_not_allowed() {
        val offers = listOf(
            offer(1, GroupKind.FILE, mb),
            offer(2, GroupKind.APP, mb),
            offer(3, GroupKind.OBB, mb),
            offer(4, GroupKind.APP_DATA, mb)
        )
        val d = AutoAccept.decide(offers, enabled = true, includeApps = false, canReceive = everything, freeBytes = roomy)
        assertEquals(listOf(1), d.accepted)
        assertEquals(listOf(2, 3, 4), d.ask.map { it.id })
        assertEquals(AskWhy.APPS, d.why)
    }

    @Test
    fun apps_are_accepted_when_allowed() {
        val offers = listOf(offer(1, GroupKind.FILE, mb), offer(2, GroupKind.APP, mb), offer(3, GroupKind.OBB, mb))
        val d = AutoAccept.decide(offers, enabled = true, includeApps = true, canReceive = everything, freeBytes = roomy)
        assertEquals(listOf(1, 2, 3), d.accepted)
        assertTrue(d.ask.isEmpty())
    }

    @Test
    fun only_apps_offered_and_not_allowed_means_nothing_is_accepted() {
        val offers = listOf(offer(2, GroupKind.APP, mb))
        val d = AutoAccept.decide(offers, enabled = true, includeApps = false, canReceive = everything, freeBytes = roomy)
        assertTrue(d.accepted.isEmpty())
        assertEquals(listOf(2), d.ask.map { it.id })
        assertEquals(AskWhy.APPS, d.why)
    }

    @Test
    fun not_enough_room_asks_about_everything() {
        val offers = listOf(offer(1, GroupKind.FILE, 900 * mb))
        // 900 MB offered, 1000 MB free: the 150 MB that must stay free does not fit
        val d = AutoAccept.decide(offers, enabled = true, includeApps = true, canReceive = everything, freeBytes = 1000 * mb)
        assertTrue(d.accepted.isEmpty())
        assertEquals(offers, d.ask)
        assertEquals(AskWhy.SPACE, d.why)
    }

    @Test
    fun exactly_enough_room_is_accepted() {
        val offers = listOf(offer(1, GroupKind.FILE, 850 * mb))
        val d = AutoAccept.decide(offers, enabled = true, includeApps = true, canReceive = everything, freeBytes = 1000 * mb)
        assertEquals(listOf(1), d.accepted)
        assertTrue(d.ask.isEmpty())
    }

    @Test
    fun unknown_free_space_does_not_block() {
        val offers = listOf(offer(1, GroupKind.FILE, 5000 * mb))
        val d = AutoAccept.decide(offers, enabled = true, includeApps = true, canReceive = everything, freeBytes = -1)
        assertEquals(listOf(1), d.accepted)
    }

    @Test
    fun unsupported_groups_are_left_out_and_never_asked() {
        val offers = listOf(offer(1, GroupKind.FILE, mb), offer(2, GroupKind.APP_DATA, mb))
        val d = AutoAccept.decide(
            offers, enabled = true, includeApps = true,
            canReceive = { it.kind != GroupKind.APP_DATA }, freeBytes = roomy
        )
        assertEquals(listOf(1), d.accepted)
        assertTrue(d.ask.isEmpty())
    }

    @Test
    fun when_nothing_is_supported_the_usual_screen_explains() {
        val offers = listOf(offer(2, GroupKind.OBB, mb))
        val d = AutoAccept.decide(offers, enabled = true, includeApps = true, canReceive = { false }, freeBytes = roomy)
        assertTrue(d.accepted.isEmpty())
        assertEquals(offers, d.ask)
        assertEquals(AskWhy.NOTHING_SUPPORTED, d.why)
    }

    @Test
    fun retry_presets() {
        assertEquals(0, RetryPolicy.off().maxAttempts)
        assertEquals(3, RetryPolicy().maxAttempts)
        assertEquals(8, RetryPolicy.persistent().maxAttempts)
        assertTrue(RetryPolicy.persistent().delaysMs.sum() in 200_000L..300_000L)
    }
}
