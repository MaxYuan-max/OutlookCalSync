package com.maxyuan.outlookcalsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CalendarRoutingTest {
    private val primary = OutlookCalendar("primary-id", "Calendar", "Calendar", "", isDefault = true, canEdit = true)
    private val secondary = OutlookCalendar("secondary-id", "People Watch", "People Watch", "", isDefault = false, canEdit = true)

    private fun event(source: OutlookCalendar, vararg categories: String) = OutlookEvent(
        id = "event-id", iCalUId = "event-uid", subject = "test event", startMillis = 1000, endMillis = 2000,
        isAllDay = false, location = "", description = "", reminderMinutes = null,
        showAs = "busy", response = "accepted", lastModified = "", changeKey = "",
        categories = categories.toList(), calHash = sourceCalendarHash(source.id),
    )

    @Test fun separateSourcesUseSeparateLocalCalendarsWithoutCategorySplitting() {
        val p = event(primary)
        val s = event(secondary)
        val routing = CalendarRouting(listOf(primary, secondary), listOf(p, s), splitByCategory = false)

        assertEquals("outlook_sync", routing.targetFor(p).name)
        assertEquals("Outlook", routing.targetFor(p).displayName)
        assertEquals("Outlook · People Watch", routing.targetFor(s).displayName)
        assertNotEquals(routing.targetFor(p).name, routing.targetFor(s).name)
        assertNotEquals(eventSyncKey(p), eventSyncKey(s))
        assertEquals(2, routing.targets.size)
    }

    @Test fun secondaryWithoutEligibleEventsStillGetsItsOwnCalendar() {
        val p = event(primary)
        val routing = CalendarRouting(listOf(primary, secondary), listOf(p), splitByCategory = false)

        assertEquals(setOf("Outlook", "Outlook · People Watch"), routing.targets.map { it.displayName }.toSet())
    }

    @Test fun sameCategoryInBothSourcesDoesNotMergeTheEvents() {
        val p = event(primary, "工作")
        val s = event(secondary, "工作")
        val routing = CalendarRouting(listOf(primary, secondary), listOf(p, s), splitByCategory = true)

        assertEquals("Outlook · Calendar · 工作", routing.targetFor(p).displayName)
        assertEquals("Outlook · People Watch · 工作", routing.targetFor(s).displayName)
        assertNotEquals(routing.targetFor(p).name, routing.targetFor(s).name)
        assertEquals(4, routing.targets.size)
    }

    @Test fun uncategorizedEventsStayInTheirOwnSource() {
        val p = event(primary, "工作")
        val s = event(secondary)
        val routing = CalendarRouting(listOf(primary, secondary), listOf(p, s), splitByCategory = true)

        assertEquals("Outlook · People Watch", routing.targetFor(s).displayName)
        assertNotEquals(routing.targetFor(p).name, routing.targetFor(s).name)
    }

    @Test fun sourceRenameAndSelectionOrderKeepTheSameDestinationIdentity() {
        val p = event(primary)
        val s = event(secondary)
        val renamed = secondary.copy(name = "Renamed", displayName = "Renamed")
        val before = CalendarRouting(listOf(primary, secondary), listOf(p, s), splitByCategory = false)
        val after = CalendarRouting(listOf(renamed, primary), listOf(s, p), splitByCategory = false)

        assertEquals(before.targetFor(p).name, after.targetFor(p).name)
        assertEquals(before.targetFor(s).name, after.targetFor(s).name)
    }

    @Test fun sourcesWithTheSameNameStillGetDifferentDestinations() {
        val other = secondary.copy(id = "other-id")
        val first = event(secondary)
        val second = event(other)
        val routing = CalendarRouting(listOf(secondary, other), listOf(first, second), splitByCategory = false)

        assertNotEquals(routing.targetFor(first).name, routing.targetFor(second).name)
    }

    @Test fun keepsSourceQualifiedKeysFromThePreviouslyMergedCalendar() {
        val p = event(primary)
        val s = event(secondary)
        val routing = CalendarRouting(listOf(primary, secondary), listOf(p, s), splitByCategory = false)

        assertEquals(eventSyncKey(p), routing.normalizeStoredKey(eventSyncKey(p)))
        assertEquals(eventSyncKey(s), routing.normalizeStoredKey(eventSyncKey(s)))
        assertNotEquals("outlook_sync", routing.targetFor(s).name)
        assertEquals("ba7816bf8f01cfea", sourceCalendarHash("abc"))
    }

    @Test fun onlyReconcilesEventsFromSelectedSources() {
        val s = event(secondary)
        val routing = CalendarRouting(listOf(secondary), listOf(s), splitByCategory = false)

        assertNull(routing.normalizeStoredKey(eventSyncKey(event(primary))))
        assertNull(routing.normalizeStoredKey("event-uid|1000"))
        assertNull(routing.normalizeStoredKey("malformed-key"))
        assertTrue(routing.targetFor(s).name.startsWith("outlook_sync_source_"))
    }

    @Test fun legacyKeysWithoutSourceAreOnlyRecognizedForThePrimaryCalendar() {
        val p = event(primary)
        val routing = CalendarRouting(listOf(primary, secondary), listOf(p), splitByCategory = false)

        assertEquals(eventSyncKey(p), routing.normalizeStoredKey("event-uid|1000"))
        assertNull(routing.normalizeStoredKey("event-uid|not-a-timestamp"))
    }

    @Test fun unknownSourceCannotFallBackToThePrimaryCalendar() {
        val s = event(secondary)
        assertThrows(IllegalStateException::class.java) {
            CalendarRouting(listOf(primary), listOf(s), splitByCategory = false)
        }
    }

    @Test fun baseTargetAndCalendarNameClassificationWorkForMigrationAndCleanup() {
        val s = event(secondary, "工作")
        val routing = CalendarRouting(listOf(primary, secondary), listOf(s), splitByCategory = true)

        assertEquals(
            "outlook_sync_source_${sourceCalendarHash(secondary.id)}",
            routing.baseTargetForKey(eventSyncKey(s))?.name,
        )
        assertNull(routing.baseTargetForKey("bad"))

        assertFalse(isCategoryCalendarName("outlook_sync"))
        assertFalse(isCategoryCalendarName("outlook_sync_source_9885a2eb7b8ec973"))
        assertTrue(isCategoryCalendarName("outlook_sync_category_1234567890abcdef"))
        assertTrue(isCategoryCalendarName("outlook_sync_source_9885a2eb7b8ec973_category_1234567890abcdef"))
        assertTrue(isCategoryCalendarName("outlook_sync_a1b2c3d4"))

        assertNull(sourceHashFromCalendarName("outlook_sync"))
        assertNull(sourceHashFromCalendarName("outlook_sync_category_1234"))
        assertEquals("9885a2eb7b8ec973", sourceHashFromCalendarName("outlook_sync_source_9885a2eb7b8ec973"))
        assertEquals("9885a2eb7b8ec973", sourceHashFromCalendarName("outlook_sync_source_9885a2eb7b8ec973_category_abcd"))

        assertTrue(isPrimaryLocalCalendarName("outlook_sync"))
        assertTrue(isPrimaryLocalCalendarName("outlook_sync_category_1234"))
        assertFalse(isPrimaryLocalCalendarName("outlook_sync_source_9885a2eb7b8ec973"))
        assertFalse(isPrimaryLocalCalendarName("outlook_sync_source_9885a2eb7b8ec973_category_abcd"))
    }
}
