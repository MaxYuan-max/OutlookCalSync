package com.maxyuan.outlookcalsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

class MeetingReminderTest {
    private val minute = 60_000L

    private fun event(
        uid: String,
        startMin: Long,
        reminderMin: Int? = 15,
        title: String = uid,
        joinUrl: String = "",
    ) = OutlookEvent(
        id = uid, iCalUId = uid, subject = title,
        startMillis = startMin * minute, endMillis = (startMin + 60) * minute,
        isAllDay = false, location = "Room A", description = "",
        reminderMinutes = reminderMin, showAs = "busy", response = "accepted",
        lastModified = "", changeKey = "ck", calHash = "src", joinUrl = joinUrl,
    )

    @Test fun buildsUpcomingRemindersAndDropsStaleOrNoReminderEvents() {
        val now = 100 * minute
        val items = MeetingReminderPolicy.fromSyncedEvents(
            listOf(
                event("no-rem", 130, reminderMin = null),
                event("stale", 100, reminderMin = 15), // fireAt = 85 (< 95)
                event("grace", 112, reminderMin = 15), // fireAt = 97 (>= 95)
                event("later", 160, reminderMin = 15), // fireAt = 145
            ),
            now,
        )

        assertEquals(listOf("grace", "later"), items.map { it.title })
        assertEquals(97 * minute, items[0].fireAtMillis)
        assertEquals(145 * minute, items[1].fireAtMillis)
    }

    @Test fun groupsSimultaneousMeetingsIntoOneAlertAndRespectsDismissed() {
        val now = 100 * minute
        val items = MeetingReminderPolicy.fromSyncedEvents(
            listOf(
                event("m1", 120, 15, "Meeting 1"),
                event("m2", 120, 15, "Meeting 2"),
                event("m3", 150, 15, "Meeting 3"),
            ),
            now,
        )

        val first = MeetingReminderPolicy.nextAlert(items, emptySet(), null, now) as NextAlert.Scheduled
        assertEquals(105 * minute, first.fireAtMillis)
        assertEquals(listOf("Meeting 1", "Meeting 2"), first.items.map { it.title })

        val afterDismiss = MeetingReminderPolicy.nextAlert(
            items,
            setOf(items[0].key, items[1].key),
            null,
            now,
        ) as NextAlert.Scheduled
        assertEquals(listOf("Meeting 3"), afterDismiss.items.map { it.title })
    }

    @Test fun autoSnoozesEveryFiveMinutesAndStopsAtCapOrPastStartLimit() {
        val item = MeetingReminderPolicy.fromSyncedEvents(listOf(event("m1", 120, 15, "Sync")), 100 * minute).single()

        val firstSnooze = MeetingReminderPolicy.nextAutoSnooze(listOf(item), 0, isTest = false, nowMillis = 106 * minute)!!
        assertEquals(111 * minute, firstSnooze.fireAtMillis)
        assertEquals(1, firstSnooze.autoCount)

        // Past start + 15 min -> stops auto-snoozing
        assertNull(MeetingReminderPolicy.nextAutoSnooze(listOf(item), 1, isTest = false, nowMillis = 135 * minute))

        // At max cap -> stops auto-snoozing
        assertNull(
            MeetingReminderPolicy.nextAutoSnooze(
                listOf(item),
                MeetingReminderPolicy.MAX_AUTO_SNOOZES,
                isTest = false,
                nowMillis = 110 * minute,
            ),
        )
    }

    @Test fun snoozeTakesPrecedenceOverLaterScheduledAlertAndRoundTripsJson() {
        val now = 100 * minute
        val items = MeetingReminderPolicy.fromSyncedEvents(
            listOf(
                event("m1", 115, 15, "Current", joinUrl = "https://teams.microsoft.com/l/meetup-join/example"),
                event("m2", 160, 15, "Later"),
            ),
            now,
        )
        val snooze = MeetingReminderPolicy.manualSnooze(listOf(items[0]), isTest = false, nowMillis = now)
        val decodedSnooze = MeetingReminderPolicy.decodeSnooze(MeetingReminderPolicy.encodeSnooze(snooze))!!
        val decodedItems = MeetingReminderPolicy.decodeItems(MeetingReminderPolicy.encodeItems(items))

        assertEquals(snooze, decodedSnooze)
        assertEquals(items, decodedItems)

        val next = MeetingReminderPolicy.nextAlert(decodedItems, setOf(items[0].key), decodedSnooze, now)
        assertTrue(next is NextAlert.Scheduled)
        assertEquals(listOf("Later"), next!!.items.map { it.title })
    }

    @Test fun dismissedRemovesOnlyMatchingSnoozedItemAndKeepsLaterScheduled() {
        val now = 100 * minute
        val items = MeetingReminderPolicy.fromSyncedEvents(
            listOf(
                event("m1", 115, 15, "Current"),
                event("m2", 160, 15, "Later"),
            ),
            now,
        )
        val snooze = MeetingReminderPolicy.manualSnooze(listOf(items[0]), isTest = false, nowMillis = now)

        val nextWhenActive = MeetingReminderPolicy.nextAlert(items, emptySet(), snooze, now)
        assertTrue(nextWhenActive is NextAlert.Snoozed)
        assertEquals(105 * minute, nextWhenActive!!.fireAtMillis)

        val nextWhenDismissed = MeetingReminderPolicy.nextAlert(items, setOf(items[0].key), snooze, now)
        assertTrue(nextWhenDismissed is NextAlert.Scheduled)
        assertEquals(listOf("Later"), nextWhenDismissed!!.items.map { it.title })
    }

    @Test fun clockTargetMinuteAvoidsPastWrapAndHandlesMidnightRollover() {
        val zone = ZoneId.of("Asia/Shanghai")
        val day = LocalDate.of(2026, 11, 27)
        fun ms(d: LocalDate, h: Int, m: Int, s: Int = 0) =
            d.atTime(h, m, s).atZone(zone).toInstant().toEpochMilli()

        // Normal 1-minute lead wake: 13:54:00 -> target 13:55
        assertEquals(
            LocalTime.of(13, 55),
            MeetingReminderPolicy.clockTargetMinute(ms(day, 13, 55, 0), ms(day, 13, 54, 0), zone),
        )
        // Late wake at 13:54:50 -> within 15s of 13:55, rounds up to 13:56 so it never wraps to tomorrow
        assertEquals(
            LocalTime.of(13, 56),
            MeetingReminderPolicy.clockTargetMinute(ms(day, 13, 55, 0), ms(day, 13, 54, 50), zone),
        )
        // Midnight rollover: 23:59:00 -> target 00:00
        assertEquals(
            LocalTime.of(0, 0),
            MeetingReminderPolicy.clockTargetMinute(ms(day.plusDays(1), 0, 0, 0), ms(day, 23, 59, 0), zone),
        )
        // Lead wake time is 1 minute ahead, clamped to now
        assertEquals(ms(day, 13, 54, 0), MeetingReminderPolicy.scheduleWakeAt(ms(day, 13, 55, 0), ms(day, 13, 0, 0)))
        assertEquals(ms(day, 13, 54, 40), MeetingReminderPolicy.scheduleWakeAt(ms(day, 13, 55, 0), ms(day, 13, 54, 40)))
        assertEquals(ms(day, 13, 55, 0), MeetingReminderPolicy.clockTargetEpochMillis(ms(day, 13, 55, 0), ms(day, 13, 54, 0), zone))
        assertEquals(ms(day.plusDays(1), 0, 0, 0), MeetingReminderPolicy.clockTargetEpochMillis(ms(day.plusDays(1), 0, 0, 0), ms(day, 23, 59, 0), zone))
    }

    @Test fun preArmSelectsOnlyUnarmedBatchesWithin18HoursAndPrunesStaleIds() {
        val now = 100 * minute
        val items = MeetingReminderPolicy.fromSyncedEvents(
            listOf(
                event("soon1", 130, 15, "Soon 1"), // fireAt = 115 (+15m)
                event("soon2", 130, 15, "Soon 2"), // same minute as soon1
                event("later", 500, 15, "Later"), // fireAt = 485 (+6h25m)
                event("tooFar", 100 + 20 * 60, 15, "Tomorrow Far"), // fireAt = +19h45m (> 18h)
            ),
            now,
        )

        val initialBatches = MeetingReminderPolicy.batchesToPreArm(items, emptySet(), emptySet(), now)
        assertEquals(2, initialBatches.size)
        assertEquals(listOf("Soon 1", "Soon 2"), initialBatches[0].items.map { it.title })
        assertEquals(listOf("Later"), initialBatches[1].items.map { it.title })

        val armed = setOf(MeetingReminderPolicy.armId(items[0]), "stale-key@12345")
        assertTrue(MeetingReminderPolicy.isBatchArmed(initialBatches[0].items, armed))
        val remaining = MeetingReminderPolicy.batchesToPreArm(items, emptySet(), armed, now)
        assertEquals(listOf("Later"), remaining.single().items.map { it.title })

        val summary = MeetingReminderPolicy.preArmSummary(items, emptySet(), armed, now)
        assertEquals(PreArmSummary(armedBatches = 1, pendingBatches = 1), summary)
        assertEquals(setOf(MeetingReminderPolicy.armId(items[0])), MeetingReminderPolicy.pruneArmedIds(armed, items))
    }

    @Test fun verifyClockAlarmDetectsBalBlockAndAcceptsVerifiedOrMaskedAlarms() {
        val ownPkg = "com.maxyuan.outlookcalsync"
        val clockPkg = "com.coloros.alarmclock"
        val target = 1_797_000_000_000L

        // 锁屏 BAL 被拦：after 没变成目标闹钟，必须判为失败
        assertFalse(
            MeetingReminderPolicy.verifyClockAlarmSet(
                beforeTriggerMillis = null, beforeCreatorPkg = null,
                afterTriggerMillis = null, afterCreatorPkg = null,
                expectedTriggerMillis = target, ownPackageName = ownPkg, screenUnlocked = false,
            ),
        )
        // 亮屏 BAL 成功：after 出现系统时钟的目标闹钟
        assertTrue(
            MeetingReminderPolicy.verifyClockAlarmSet(
                beforeTriggerMillis = null, beforeCreatorPkg = null,
                afterTriggerMillis = target, afterCreatorPkg = clockPkg,
                expectedTriggerMillis = target, ownPackageName = ownPkg, screenUnlocked = true,
            ),
        )
        // 仅有自己的闹钟不算成功
        assertFalse(
            MeetingReminderPolicy.verifyClockAlarmSet(
                beforeTriggerMillis = null, beforeCreatorPkg = null,
                afterTriggerMillis = target, afterCreatorPkg = ownPkg,
                expectedTriggerMillis = target, ownPackageName = ownPkg, screenUnlocked = true,
            ),
        )
        // 解锁态下被用户更早的个人闹钟遮挡时仍允许通过，锁屏态不放行
        assertTrue(
            MeetingReminderPolicy.verifyClockAlarmSet(
                beforeTriggerMillis = target - 3_600_000L, beforeCreatorPkg = clockPkg,
                afterTriggerMillis = target - 3_600_000L, afterCreatorPkg = clockPkg,
                expectedTriggerMillis = target, ownPackageName = ownPkg, screenUnlocked = true,
            ),
        )
        assertFalse(
            MeetingReminderPolicy.verifyClockAlarmSet(
                beforeTriggerMillis = target - 3_600_000L, beforeCreatorPkg = clockPkg,
                afterTriggerMillis = target - 3_600_000L, afterCreatorPkg = clockPkg,
                expectedTriggerMillis = target, ownPackageName = ownPkg, screenUnlocked = false,
            ),
        )
    }
}
