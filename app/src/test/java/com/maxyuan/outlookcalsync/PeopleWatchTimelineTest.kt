package com.maxyuan.outlookcalsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset

class PeopleWatchTimelineTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val day = LocalDate.of(2026, 12, 11)

    private fun ms(date: LocalDate, h: Int, m: Int): Long =
        date.atTime(h, m).atZone(zone).toInstant().toEpochMilli()

    private fun secEvent(
        key: String,
        title: String,
        startH: Int,
        startM: Int,
        endH: Int,
        endM: Int,
        calHash: String = "pw",
        calName: String = "People Watch",
        description: String = "",
        location: String = "",
        date: LocalDate = day,
    ) = SecondaryEvent(
        key = key,
        calendarName = calName,
        calHash = calHash,
        subject = title,
        startMillis = ms(date, startH, startM),
        endMillis = ms(date, endH, endM),
        isAllDay = false,
        location = location,
        description = description,
        showAs = "busy",
    )

    @Test fun extractsPeopleFiltersEventsAndHidesUnknownMeetings() {
        val desc = """
            Organizer: Alice Wang

            Attendees:
            - Bob Chen
            - Carol Li

            Tentative:
            - Dave Zhou
        """.trimIndent()
        val meeting = secEvent("k1", "AI HOR uarch design", 15, 0, 15, 45, description = desc, location = "Coral")
        val unknown = secEvent("k2", "未知会议", 14, 0, 15, 0, description = "Organizer: Bob Chen")

        val people = PeopleWatchTimeline.extractPeople(meeting)
        assertEquals("Alice Wang", people.organizer)
        assertEquals(listOf("Bob Chen", "Carol Li"), people.attendees)
        assertEquals(listOf("Dave Zhou"), people.tentative)
        assertEquals(listOf("Bob Chen", "Alice Wang", "Carol Li", "Dave Zhou"), PeopleWatchTimeline.frequentPeople(listOf(meeting, unknown)))

        assertTrue(PeopleWatchTimeline.matchesFilter(meeting, "Coral", "Carol Li", hideUnknown = true))
        assertFalse(PeopleWatchTimeline.matchesFilter(unknown, "", null, hideUnknown = true))
        assertTrue(PeopleWatchTimeline.matchesFilter(unknown, "", "Bob Chen", hideUnknown = false))
    }

    @Test fun packsOverlappingMeetingsIntoColumnsAndExpandsSpanWhenRightIsFree() {
        val a = secEvent("a", "Long 14-17", 14, 0, 17, 0)
        val b = secEvent("b", "Short 14-15 A", 14, 0, 15, 0)
        val c = secEvent("c", "Short 14-15 B", 14, 0, 15, 0)
        val d = secEvent("d", "After 15-16", 15, 0, 16, 0)
        val solo = secEvent("e", "Evening 19-20", 19, 0, 20, 0)

        val blocks = PeopleWatchTimeline.layoutTimedBlocks(listOf(a, b, c, d, solo), day, zone)
        val byKey = blocks.associateBy { it.event.key }

        // Cluster 1 (a, b, c, d): max 3 concurrent at 14:00-15:00
        assertEquals(3, byKey.getValue("a").columnCount)
        assertEquals(0, byKey.getValue("a").columnIndex)
        assertEquals(1, byKey.getValue("a").columnSpan)

        assertEquals(1, byKey.getValue("b").columnIndex)
        assertEquals(2, byKey.getValue("c").columnIndex)

        // d starts at 15:00 when cols 1 & 2 are both free -> takes col 1 and spans 2 columns!
        assertEquals(3, byKey.getValue("d").columnCount)
        assertEquals(1, byKey.getValue("d").columnIndex)
        assertEquals(2, byKey.getValue("d").columnSpan)

        // Cluster 2 (solo): separate cluster with full width
        assertEquals(1, byKey.getValue("e").columnCount)
        assertEquals(0, byKey.getValue("e").columnIndex)
        assertEquals(1, byKey.getValue("e").columnSpan)
    }

    @Test fun handlesUtcAllDayAndLocalTimedEventsOnSelectedDate() {
        val allDay = SecondaryEvent(
            key = "ad",
            calendarName = "People Watch",
            calHash = "pw",
            subject = "Alice OOO",
            startMillis = day.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(),
            endMillis = day.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(),
            isAllDay = true,
            location = "",
            description = "",
            showAs = "oof",
        )
        val timed = secEvent("t1", "Syncup", 13, 0, 14, 0)
        val otherDay = secEvent("t2", "Next Day", 10, 0, 11, 0, date = day.plusDays(1))

        val agenda = PeopleWatchTimeline.buildDayAgenda(listOf(allDay, timed, otherDay), day, zone)
        assertEquals(listOf("Alice OOO"), agenda.allDay.map { it.subject })
        assertEquals(listOf("Syncup"), agenda.timed.map { it.event.subject })
        assertEquals(13 * 60, agenda.timed.single().startMinute)
        assertEquals(14 * 60, agenda.timed.single().endMinute)
    }

    @Test fun snapshotMergePreservesFailedSecondarySourceDropsUnselectedAndRoundTripsJson() {
        val pwCal = OutlookCalendar("pw-id", "People Watch", "People Watch", "a@b.com", isDefault = false, canEdit = true)
        val teamCal = OutlookCalendar("team-id", "Team", "Team", "a@b.com", isDefault = false, canEdit = false)
        val pwHash = sourceCalendarHash(pwCal.id)
        val teamHash = sourceCalendarHash(teamCal.id)

        val prev = SecondarySnapshot(
            updatedAtMillis = 1000L,
            calendarNames = listOf("People Watch", "Team", "Old"),
            events = listOf(
                secEvent("old-pw", "Old PW", 9, 0, 10, 0, calHash = pwHash),
                secEvent("keep-team", "Team Event", 10, 0, 11, 0, calHash = teamHash, calName = "Team"),
                secEvent("drop-old", "Removed Cal", 11, 0, 12, 0, calHash = "removed"),
            ),
        )
        val freshPw = listOf(
            secEvent("new-pw", "Fresh PW", 14, 0, 15, 0, calHash = pwHash, location = "Room 1"),
        )

        // teamCal selected but failed this round -> keep its cached event; pwCal succeeded -> replace; removed -> drop
        val merged = SecondaryCalendarPolicy.mergeSnapshot(
            previous = prev,
            selectedSecondary = listOf(pwCal, teamCal),
            succeededSecondary = listOf(pwCal),
            fetchedEvents = freshPw,
            nowMillis = 2000L,
        )
        assertEquals(listOf("People Watch", "Team"), merged.calendarNames)
        assertEquals(listOf("keep-team", "new-pw"), merged.events.map { it.key })

        val decoded = SecondaryCalendarPolicy.decode(SecondaryCalendarPolicy.encode(merged))
        assertEquals(merged, decoded)
    }
}
