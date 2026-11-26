package com.maxyuan.outlookcalsync

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

internal const val DEFAULT_EVENING_REMINDER_MINUTE = 21 * 60

internal data class EveningAlarm(val date: LocalDate, val at: Instant)

internal object EveningReminderPolicy {
    private val clockFormat = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)

    fun timeFor(minute: Int): LocalTime = LocalTime.ofSecondOfDay(minute * 60L)

    fun formatTime(time: LocalTime): String = time.format(clockFormat)

    /** 当晚过了设置时间、但还未处理时，可以在当晚补发。 */
    fun nextAlarm(
        now: Instant,
        zone: ZoneId,
        time: LocalTime,
        handled: LocalDate?,
        skipToday: Boolean = false,
    ): EveningAlarm {
        val today = now.atZone(zone).toLocalDate()
        val date = if (handled == today || skipToday) today.plusDays(1) else today
        return EveningAlarm(date, maxOf(now, date.atTime(time).atZone(zone).toInstant()))
    }

    /** 隔夜才送达的闹钟已过期，不在早上发送新的「明天」提醒。 */
    fun isDue(alarmDate: LocalDate?, now: Instant, zone: ZoneId, time: LocalTime, handled: LocalDate?): Boolean {
        val today = now.atZone(zone).toLocalDate()
        return alarmDate == today && handled != today && !now.isBefore(today.atTime(time).atZone(zone).toInstant())
    }
}

internal data class MorningEvent(
    val syncKey: String,
    val title: String,
    val startMillis: Long,
    val endMillis: Long,
    val allDay: Boolean,
)

/** 定时日程按本地时间取 [00:00, 12:00)，全天日程沿用系统日历的 UTC 日期约定。 */
internal class MorningWindow(val date: LocalDate, private val zone: ZoneId) {
    val startMillis = date.atStartOfDay(zone).toInstant().toEpochMilli()
    val noonMillis = date.atTime(LocalTime.NOON).atZone(zone).toInstant().toEpochMilli()
    val allDayStart = date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
    val allDayEnd = date.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

    fun eventsForDigest(events: List<MorningEvent>, selectedSources: Set<String>): List<MorningEvent> = events
        .asSequence()
        .filter { belongsToSource(it.syncKey, selectedSources) && contains(it) }
        .distinctBy { it.syncKey }
        .sortedWith(compareBy<MorningEvent> { !it.allDay }.thenBy { it.startMillis }.thenBy { it.title })
        .toList()

    fun previewLine(event: MorningEvent): String {
        val whenText = if (event.allDay) "全天" else EveningReminderPolicy.formatTime(
            Instant.ofEpochMilli(event.startMillis).atZone(zone).toLocalTime(),
        )
        val title = event.title.replace(Regex("\\s+"), " ").trim().take(100).ifBlank { "(无标题)" }
        return "$whenText  $title"
    }

    private fun contains(event: MorningEvent): Boolean = if (event.allDay) {
        event.startMillis < allDayEnd && (event.startMillis >= allDayStart || event.endMillis > allDayStart)
    } else {
        event.startMillis >= startMillis && event.startMillis < noonMillis
    }

    private fun belongsToSource(key: String, selected: Set<String>): Boolean {
        val parsed = parseSyncKey(key) ?: return false
        // 不提醒手工建的事件，也不提醒当前没有勾选的来源遗留的本地副本。
        return parsed.sourceHash != null && parsed.sourceHash in selected
    }
}
