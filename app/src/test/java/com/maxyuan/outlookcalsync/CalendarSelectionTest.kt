package com.maxyuan.outlookcalsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CalendarSelectionTest {
    private fun cal(
        id: String,
        displayName: String = id,
        owner: String = "me@example.com",
        isDefault: Boolean = false,
        canEdit: Boolean = true,
    ) = OutlookCalendar(id = id, name = displayName, displayName = displayName,
        ownerAddress = owner, isDefault = isDefault, canEdit = canEdit)

    private val mine = listOf(
        cal("default", "Calendar", isDefault = true),
        cal("second", "People Watch", owner = "me@example.com"),
        cal("shared", "同事共享的日程", owner = "colleague@example.com"),
    )

    @Test fun firstInitSelectsOnlyOwn() {
        val result = CalendarSelection.resolve(mine, emptySet(), emptySet())
        assertEquals(setOf("default", "second"), result.selectedIds)
        assertEquals(setOf("default", "second", "shared"), result.knownIds)
        assertFalse(result.selected.any { it.id == "shared" })
    }

    @Test fun userUntickIsPersistent() {
        val kept = setOf("default")
        val result = CalendarSelection.resolve(mine, kept, setOf("default", "second", "shared"))
        assertEquals(setOf("default"), result.selectedIds)
    }

    @Test fun newOwnCalendarIsAutoSelected() {
        val result = CalendarSelection.resolve(mine, setOf("default"), setOf("default", "shared"))
        assertTrue("second" in result.selectedIds)
        assertFalse("shared" in result.selectedIds)
        assertEquals("People Watch", result.selected.first { it.id == "second" }.displayName)
    }

    @Test fun newSharedCalendarIsNeverAutoSelected() {
        val result = CalendarSelection.resolve(mine, setOf("default"), setOf("default", "second", "shared"))
        assertFalse("shared" in result.selectedIds)
    }

    @Test fun missingCalendarIsDroppedFromSelection() {
        val stillThere = mine.filter { it.id != "second" }
        val result = CalendarSelection.resolve(stillThere, setOf("default", "second"), setOf("default", "second"))
        assertEquals(setOf("default"), result.selectedIds)
        assertEquals(setOf("default", "shared"), result.knownIds)
    }

    @Test fun untickingEverythingLeavesNothingSelected() {
        val result = CalendarSelection.resolve(mine, emptySet(), setOf("default", "second", "shared"))
        assertEquals(emptySet<String>(), result.selectedIds)
    }

    @Test fun ownRulesFallbackToAllWhenDefaultOwnerIsEmpty() {
        val unknown = listOf(cal("a", owner = ""), cal("b", owner = ""))
        val result = CalendarSelection.resolve(unknown, emptySet(), emptySet())
        assertEquals(setOf("a", "b"), result.selectedIds)
    }

    @Test fun sharedReadOnlyStillNotAutoSelectedButCanBeChosen() {
        val accounted = mine + cal("ro", "只读共享", owner = "boss@example.com", canEdit = false)
        // 默认: 只读也不自动勾选
        val auto = CalendarSelection.resolve(accounted, setOf("default", "second"), setOf("default", "second", "shared", "ro"))
        assertFalse("ro" in auto.selectedIds)
        // 用户手动勾选后保留
        val picked = CalendarSelection.resolve(accounted, setOf("default", "ro"), setOf("default", "second", "shared", "ro"))
        assertTrue("ro" in picked.selectedIds)
    }

    @Test fun ownerAddressComparisonIsCaseInsensitive() {
        val mixed = listOf(
            cal("default", "Calendar", owner = "Me@Example.com", isDefault = true),
            cal("second", "People Watch", owner = "me@example.com"),
            cal("shared", "Other", owner = "other@example.com"),
        )
        val result = CalendarSelection.resolve(mixed, emptySet(), emptySet())
        assertEquals(setOf("default", "second"), result.selectedIds)
    }
}
