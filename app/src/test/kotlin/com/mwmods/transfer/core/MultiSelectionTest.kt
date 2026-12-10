// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiSelectionTest {
    private val a = LibraryEntry("Files/a.txt", 1, 5)
    private val b = LibraryEntry("Files/b.txt", 1, 4)
    private val c = LibraryEntry("Files/c.txt", 1, 3)
    private val d = LibraryEntry("Files/d.txt", 1, 2)
    private val e = LibraryEntry("Files/e.txt", 1, 1)
    private val visible = listOf(a, b, c, d, e)

    private fun selection() = MultiSelection<LibraryEntry> { it.relPath }

    private fun names(s: MultiSelection<LibraryEntry>) = s.entries().map { it.name }

    @Test
    fun startsEmpty() {
        val s = selection()
        assertEquals(0, s.count)
        assertTrue(s.isEmpty)
        assertFalse(s.isSelected(a))
    }

    @Test
    fun toggleTicksAndUnticksAndKeepsTheOrderOfTicking() {
        var s = selection().toggle(c).toggle(a)
        assertEquals(listOf("c.txt", "a.txt"), names(s))
        s = s.toggle(c)
        assertEquals(listOf("a.txt"), names(s))
        assertFalse(s.isSelected(c))
        assertTrue(s.isSelected(a))
    }

    @Test
    fun operationsDoNotChangeTheOldInstance() {
        val first = selection().toggle(a)
        val second = first.toggle(b)
        assertEquals(1, first.count)
        assertEquals(2, second.count)
    }

    @Test
    fun rangeTicksEverythingBetweenTheAnchorAndTheTarget() {
        val s = selection().toggle(b).selectRange(visible, d)
        assertEquals(setOf("b.txt", "c.txt", "d.txt"), names(s).toSet())
    }

    @Test
    fun rangeWorksUpwardsToo() {
        val s = selection().toggle(d).selectRange(visible, b)
        assertEquals(setOf("b.txt", "c.txt", "d.txt"), names(s).toSet())
    }

    @Test
    fun theTargetBecomesTheAnchorSoRangesCanFollowEachOther() {
        val s = selection().toggle(a).selectRange(visible, b).selectRange(visible, e)
        assertEquals(setOf("a.txt", "b.txt", "c.txt", "d.txt", "e.txt"), names(s).toSet())
    }

    @Test
    fun rangeWithNothingTickedTicksOnlyTheTarget() {
        val s = selection().selectRange(visible, c)
        assertEquals(listOf("c.txt"), names(s))
        // and it is now the anchor
        assertEquals(setOf("c.txt", "d.txt", "e.txt"), names(s.selectRange(visible, e)).toSet())
    }

    @Test
    fun rangeWhenTheAnchorIsHiddenTicksOnlyTheTarget() {
        val s = selection().toggle(a)
        val withoutA = listOf(b, c, d, e)
        assertEquals(setOf("a.txt", "d.txt"), names(s.selectRange(withoutA, d)).toSet())
    }

    @Test
    fun rangeOnATickedTargetWithoutAnchorOnlyMovesTheAnchor() {
        // a is ticked, but unticking b (the anchor) left no anchor
        val s = selection().toggle(a).toggle(b).toggle(b)
        val moved = s.selectRange(visible, a)
        assertEquals(listOf("a.txt"), names(moved))
        // a is the anchor now: the next range starts there
        assertEquals(setOf("a.txt", "b.txt", "c.txt"), names(moved.selectRange(visible, c)).toSet())
    }

    @Test
    fun rangeIgnoresATargetThatIsNotOnScreen() {
        val s = selection().toggle(a)
        assertSame(s, s.selectRange(listOf(a, b), e))
    }

    @Test
    fun untickingTheAnchorClearsIt() {
        val s = selection().toggle(a).toggle(a)
        // no anchor any more: a range only ticks its target
        assertEquals(listOf("d.txt"), names(s.selectRange(visible, d)))
    }

    @Test
    fun selectAllKeepsHiddenTicksAndDeselectAllKeepsThemToo() {
        val hidden = LibraryEntry("Videos/hidden.mp4", 1, 9)
        val s = selection().toggle(hidden).selectAll(visible)
        assertEquals(6, s.count)
        assertTrue(s.allSelected(visible))

        val back = s.deselectAll(visible)
        assertEquals(listOf("hidden.mp4"), names(back))
        assertFalse(back.allSelected(visible))
    }

    @Test
    fun allSelectedIsFalseForAnEmptyList() {
        assertFalse(selection().toggle(a).allSelected(emptyList()))
    }

    @Test
    fun retainOnlyDropsFilesThatAreGone() {
        val s = selection().toggle(a).toggle(b).toggle(c)
        val kept = s.retainOnly(setOf(a.relPath, c.relPath))
        assertEquals(listOf("a.txt", "c.txt"), names(kept))
        // nothing to drop: the very same instance comes back, so nothing is redrawn
        assertSame(kept, kept.retainOnly(setOf(a.relPath, c.relPath, "other")))
    }

    @Test
    fun retainOnlyClearsAnAnchorThatIsGone() {
        val s = selection().toggle(a).toggle(b)   // anchor b
        val kept = s.retainOnly(setOf(a.relPath))
        // no anchor any more: the range only ticks its target, and a stays ticked
        assertEquals(listOf("a.txt", "c.txt"), names(kept.selectRange(visible, c)))
    }

    @Test
    fun ofStartsWithTheGivenItemsInOrderAndNoAnchor() {
        val s = MultiSelection.of<LibraryEntry>({ it.relPath }, listOf(c, a))
        assertEquals(listOf("c.txt", "a.txt"), names(s))
        // no anchor: a range only ticks its target
        assertEquals(listOf("c.txt", "a.txt", "e.txt"), names(s.selectRange(visible, e)))
    }

    @Test
    fun ofWithNothingIsEmpty() {
        assertTrue(MultiSelection.of<LibraryEntry>({ it.relPath }, emptyList()).isEmpty)
    }

    @Test
    fun worksWithPlainPathsToo() {
        val paths = listOf("/s/a", "/s/b", "/s/c", "/s/d")
        val s = MultiSelection.of<String>({ it }, emptyList()).toggle("/s/b").selectRange(paths, "/s/d")
        assertEquals(setOf("/s/b", "/s/c", "/s/d"), s.entries().toSet())
        assertTrue(s.allSelected(listOf("/s/b", "/s/c")))
        assertFalse(s.allSelected(paths))
        assertEquals(listOf("/s/b"), s.deselectAll(listOf("/s/c", "/s/d")).entries())
    }

    @Test
    fun startingARangeModeOnATickedItemOnlyMakesItTheAnchor() {
        // what the browsers do on the first long press: [only the pressed item] is the visible list
        val s = MultiSelection.of<LibraryEntry>({ it.relPath }, listOf(a, b)).selectRange(listOf(b), b)
        assertEquals(listOf("a.txt", "b.txt"), names(s))
        assertEquals(setOf("a.txt", "b.txt", "c.txt", "d.txt"), names(s.selectRange(visible, d)).toSet())
    }
}
