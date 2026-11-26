package com.maxyuan.outlookcalsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.TimeUnit

class MorningDigestTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val tonight = LocalDate.of(2026, 11, 25)
    private val tomorrow = tonight.plusDays(1)
    private val primary = sourceCalendarHash("primary-id")
    private val peopleWatch = sourceCalendarHash("secondary-id")
    private val selected = setOf(primary, peopleWatch)

    private fun instant(day: LocalDate, time: LocalTime): Instant = day.atTime(time).atZone(zone).toInstant()

    private fun timed(id: String, day: LocalDate, time: LocalTime, source: String = primary): MorningEvent {
        val start = instant(day, time).toEpochMilli()
        return MorningEvent("$source|$id|$start", id, start, start + TimeUnit.HOURS.toMillis(1), false)
    }

    private fun allDay(id: String, start: LocalDate, end: LocalDate): MorningEvent {
        val begin = start.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        val finish = end.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        return MorningEvent("$primary|$id|$begin", id, begin, finish, true)
    }

    @Test fun digestUsesTomorrowLocalMidnightAndExcludesTwelveExactly() {
        val window = MorningWindow(tomorrow, zone)
        val midnight = timed("midnight", tomorrow, LocalTime.MIDNIGHT)
        val beforeNoon = timed("before noon", tomorrow, LocalTime.of(11, 59, 59, 999_000_000), peopleWatch)
        val events = listOf(
            timed("tonight", tonight, LocalTime.of(23, 59)),
            timed("at noon", tomorrow, LocalTime.NOON),
            beforeNoon,
            timed("afternoon", tomorrow, LocalTime.of(13, 0)),
            midnight,
            timed("another day", tomorrow.plusDays(1), LocalTime.of(9, 0)),
        )

        assertEquals(Instant.parse("2026-11-25T16:00:00Z").toEpochMilli(), window.startMillis)
        assertEquals(listOf(midnight, beforeNoon), window.eventsForDigest(events, selected))
    }

    @Test fun allDayEventsUseCalendarDatesAndIncludeAnEventContinuingIntoTomorrow() {
        val window = MorningWindow(tomorrow, zone)
        val continues = allDay("continues", tonight, tomorrow.plusDays(1))
        val tomorrowOnly = allDay("tomorrow", tomorrow, tomorrow.plusDays(1))
        val result = window.eventsForDigest(listOf(
            allDay("ends at start of tomorrow", tonight, tomorrow),
            tomorrowOnly,
            timed("morning", tomorrow, LocalTime.of(9, 0)),
            continues,
            allDay("after tomorrow", tomorrow.plusDays(1), tomorrow.plusDays(2)),
        ), selected)

        assertEquals(listOf("continues", "tomorrow", "morning"), result.map { it.title })
        assertEquals("全天  tomorrow", window.previewLine(tomorrowOnly))
    }

    @Test fun digestIgnoresOtherSourcesAndRemovesDuplicateCopiesOfASyncedEvent() {
        val window = MorningWindow(tomorrow, zone)
        val event = timed("meeting", tomorrow, LocalTime.of(9, 0))
        val secondSource = timed("meeting", tomorrow, LocalTime.of(9, 0), peopleWatch)
        val unrelated = timed("other", tomorrow, LocalTime.of(10, 0), sourceCalendarHash("not-selected"))
        val notSynced = event.copy(syncKey = "")

        val result = window.eventsForDigest(listOf(event, event, secondSource, unrelated, notSynced), selected)
        assertEquals(listOf(event, secondSource), result)
        assertEquals(listOf(event), window.eventsForDigest(result, setOf(primary)))
        assertTrue(window.eventsForDigest(result, emptySet()).isEmpty())
    }

    @Test fun previewUsesLocalTimeAndOneLineOfTitle() {
        val window = MorningWindow(tomorrow, zone)
        val event = timed("morning", tomorrow, LocalTime.of(8, 5)).copy(title = "  Design\n review  ")
        assertEquals("08:05  Design review", window.previewLine(event))
    }

    @Test fun morningWindowUsesLocalNoonOnADaylightSavingTransition() {
        val newYork = ZoneId.of("America/New_York")
        val window = MorningWindow(LocalDate.of(2026, 11, 1), newYork)
        assertEquals(TimeUnit.HOURS.toMillis(13), window.noonMillis - window.startMillis)
    }

    @Test fun defaultAlarmIsAtNinePmAndSupportsACustomTime() {
        val now = instant(tonight, LocalTime.of(18, 0))
        val default = EveningReminderPolicy.timeFor(DEFAULT_EVENING_REMINDER_MINUTE)
        val time = LocalTime.of(20, 45)

        assertEquals(LocalTime.of(21, 0), default)
        assertEquals(EveningAlarm(tonight, instant(tonight, default)), EveningReminderPolicy.nextAlarm(now, zone, default, null))
        assertEquals(EveningAlarm(tonight, instant(tonight, time)), EveningReminderPolicy.nextAlarm(now, zone, time, null))
    }

    @Test fun anUnhandledAlarmCanCatchUpLaterThatNightOnlyOnce() {
        val time = LocalTime.of(21, 0)
        val late = instant(tonight, LocalTime.of(22, 0))

        assertEquals(EveningAlarm(tonight, late), EveningReminderPolicy.nextAlarm(late, zone, time, null))
        assertTrue(EveningReminderPolicy.isDue(tonight, late, zone, time, null))
        assertFalse(EveningReminderPolicy.isDue(tonight, late, zone, time, tonight))
        assertEquals(EveningAlarm(tomorrow, instant(tomorrow, time)), EveningReminderPolicy.nextAlarm(late, zone, time, tonight))
    }

    @Test fun doesNotSendAnEarlyOrAnOvernightStaleAlarm() {
        val time = LocalTime.of(21, 0)
        assertFalse(EveningReminderPolicy.isDue(tonight, instant(tonight, LocalTime.of(20, 59)), zone, time, null))
        val nextMorning = instant(tomorrow, LocalTime.of(7, 0))
        assertFalse(EveningReminderPolicy.isDue(tonight, nextMorning, zone, time, null))
        assertEquals(EveningAlarm(tomorrow, instant(tomorrow, time)), EveningReminderPolicy.nextAlarm(nextMorning, zone, time, tonight))
    }

    @Test fun skipTodaySchedulesTomorrowWithoutMarkingHandled() {
        val time = LocalTime.of(21, 0)
        val late = instant(tonight, LocalTime.of(22, 0))

        assertEquals(
            EveningAlarm(tomorrow, instant(tomorrow, time)),
            EveningReminderPolicy.nextAlarm(late, zone, time, handled = null, skipToday = true),
        )
    }
}
