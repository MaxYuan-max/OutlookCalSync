package com.maxyuan.outlookcalsync

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import kotlin.math.abs

enum class ReminderMode(val id: Int, val label: String) {
    SYSTEM_DEFAULT(0, "系统普通提醒"),
    COLOROS_RING(1, "ColorOS 日历响铃提醒"),
    SYSTEM_SILENT_ALARM(2, "系统静音闹钟（手表原生强震、不出声）");

    companion object {
        fun fromId(id: Int): ReminderMode = entries.firstOrNull { it.id == id } ?: COLOROS_RING
    }
}

internal data class MeetingReminderItem(
    val key: String,
    val title: String,
    val location: String,
    val startMillis: Long,
    val reminderMinutes: Int,
    val fireAtMillis: Long,
    val joinUrl: String = "",
)

internal data class SnoozeBatch(
    val items: List<MeetingReminderItem>,
    val fireAtMillis: Long,
    val autoCount: Int,
    val isTest: Boolean = false,
)

internal data class AlarmBatch(
    val fireAtMillis: Long,
    val items: List<MeetingReminderItem>,
)

internal data class PreArmSummary(
    val armedBatches: Int,
    val pendingBatches: Int,
)

internal sealed class NextAlert {
    abstract val fireAtMillis: Long
    abstract val items: List<MeetingReminderItem>

    data class Scheduled(
        override val fireAtMillis: Long,
        override val items: List<MeetingReminderItem>,
    ) : NextAlert()

    data class Snoozed(val batch: SnoozeBatch) : NextAlert() {
        override val fireAtMillis: Long get() = batch.fireAtMillis
        override val items: List<MeetingReminderItem> get() = batch.items
    }
}

internal object MeetingReminderPolicy {
    const val ALARM_LEAD_MS = 60_000L
    const val MIN_CLOCK_FUTURE_MS = 15_000L
    const val VIBRATE_DURATION_MS = 60_000L
    const val SNOOZE_DELAY_MS = 5 * 60_000L
    const val MAX_AUTO_SNOOZES = 6
    const val MAX_TEST_AUTO_SNOOZES = 3
    const val GROUP_WINDOW_MS = 30_000L
    const val STALE_GRACE_MS = 5 * 60_000L
    const val PAST_START_AUTO_SNOOZE_LIMIT_MS = 15 * 60_000L
    const val PRE_ARM_WINDOW_MS = 18 * 60 * 60_000L
    const val MAX_PRE_ARM_BATCHES = 8
    const val CLOCK_VERIFY_TOLERANCE_MS = 90_000L

    /** 提前 1 分钟唤醒后台，向系统时钟写入精准整分静音闹钟。 */
    fun scheduleWakeAt(fireAtMillis: Long, nowMillis: Long): Long =
        maxOf(nowMillis, fireAtMillis - ALARM_LEAD_MS)

    private fun clockTargetZoned(fireAtMillis: Long, nowMillis: Long, zone: ZoneId): ZonedDateTime {
        val effective = maxOf(fireAtMillis, nowMillis + MIN_CLOCK_FUTURE_MS)
        val zdt = Instant.ofEpochMilli(effective).atZone(zone)
        val truncated = zdt.truncatedTo(ChronoUnit.MINUTES)
        return if (zdt.second > 0 || zdt.nano > 0) truncated.plusMinutes(1) else truncated
    }

    /** 计算传给系统时钟 ACTION_SET_ALARM 的时分，确保至少比当前晚 15 秒避免落到明天。 */
    fun clockTargetMinute(fireAtMillis: Long, nowMillis: Long, zone: ZoneId): LocalTime =
        clockTargetZoned(fireAtMillis, nowMillis, zone).toLocalTime()

    fun clockTargetEpochMillis(fireAtMillis: Long, nowMillis: Long, zone: ZoneId): Long =
        clockTargetZoned(fireAtMillis, nowMillis, zone).toInstant().toEpochMilli()

    fun armId(item: MeetingReminderItem): String = "${item.key}@${item.fireAtMillis}"

    fun pruneArmedIds(armed: Set<String>, upcoming: List<MeetingReminderItem>): Set<String> {
        val activeIds = upcoming.mapTo(HashSet()) { armId(it) }
        return armed.filterTo(HashSet()) { it in activeIds }
    }

    /** 同分钟批次只要已有任一条目预写成功，系统时钟该分钟已有静音闹钟，无需重复写入。 */
    fun isBatchArmed(items: List<MeetingReminderItem>, armed: Set<String>): Boolean =
        items.any { armId(it) in armed }

    fun groupUpcomingBatches(
        upcoming: List<MeetingReminderItem>,
        dismissed: Set<String>,
        nowMillis: Long,
        windowMs: Long = PRE_ARM_WINDOW_MS,
    ): List<AlarmBatch> {
        val eligible = upcoming
            .filter {
                it.key !in dismissed &&
                    it.fireAtMillis > nowMillis + MIN_CLOCK_FUTURE_MS &&
                    it.fireAtMillis <= nowMillis + windowMs
            }
            .sortedWith(compareBy<MeetingReminderItem> { it.fireAtMillis }.thenBy { it.startMillis }.thenBy { it.title })
        val result = ArrayList<AlarmBatch>()
        var i = 0
        while (i < eligible.size) {
            val firstFire = eligible[i].fireAtMillis
            val cutoff = firstFire + GROUP_WINDOW_MS
            val group = ArrayList<MeetingReminderItem>()
            while (i < eligible.size && eligible[i].fireAtMillis <= cutoff) {
                group += eligible[i]
                i++
            }
            result += AlarmBatch(firstFire, group)
        }
        return result
    }

    fun batchesToPreArm(
        upcoming: List<MeetingReminderItem>,
        dismissed: Set<String>,
        armed: Set<String>,
        nowMillis: Long,
    ): List<AlarmBatch> = groupUpcomingBatches(upcoming, dismissed, nowMillis)
        .filter { !isBatchArmed(it.items, armed) }
        .take(MAX_PRE_ARM_BATCHES)

    fun preArmSummary(
        upcoming: List<MeetingReminderItem>,
        dismissed: Set<String>,
        armed: Set<String>,
        nowMillis: Long,
    ): PreArmSummary {
        val all = groupUpcomingBatches(upcoming, dismissed, nowMillis)
        val armedCount = all.count { isBatchArmed(it.items, armed) }
        return PreArmSummary(armedBatches = armedCount, pendingBatches = all.size - armedCount)
    }

    /**
     * 校验 ACTION_SET_ALARM 是否真的在系统时钟里落地：
     * - 优先检查调用后 `AlarmManager.nextAlarmClock` 是否出现来自非本 App 且时间匹配的新闹钟；
     * - 若调用前已有更早的其它系统闹钟遮挡了 `nextAlarmClock`，仅在亮屏解锁态下视作成功。
     */
    fun verifyClockAlarmSet(
        beforeTriggerMillis: Long?,
        beforeCreatorPkg: String?,
        afterTriggerMillis: Long?,
        afterCreatorPkg: String?,
        expectedTriggerMillis: Long,
        ownPackageName: String,
        screenUnlocked: Boolean,
    ): Boolean {
        if (afterTriggerMillis != null &&
            afterCreatorPkg != ownPackageName &&
            abs(afterTriggerMillis - expectedTriggerMillis) <= CLOCK_VERIFY_TOLERANCE_MS
        ) {
            return true
        }
        val maskedByEarlierExternalAlarm = beforeTriggerMillis != null &&
            beforeCreatorPkg != ownPackageName &&
            beforeTriggerMillis < expectedTriggerMillis - CLOCK_VERIFY_TOLERANCE_MS
        return screenUnlocked && maskedByEarlierExternalAlarm
    }

    fun fromSyncedEvents(events: List<OutlookEvent>, nowMillis: Long): List<MeetingReminderItem> = events
        .asSequence()
        .mapNotNull { e ->
            val minutes = e.reminderMinutes?.takeIf { it >= 0 } ?: return@mapNotNull null
            val fireAt = e.startMillis - minutes * 60_000L
            if (fireAt < nowMillis - STALE_GRACE_MS) return@mapNotNull null
            MeetingReminderItem(
                key = eventSyncKey(e),
                title = e.subject.ifBlank { "(无标题)" },
                location = e.location,
                startMillis = e.startMillis,
                reminderMinutes = minutes,
                fireAtMillis = fireAt,
                joinUrl = e.joinUrl,
            )
        }
        .distinctBy { it.key }
        .sortedWith(compareBy<MeetingReminderItem> { it.fireAtMillis }.thenBy { it.startMillis }.thenBy { it.title })
        .toList()

    fun pruneDismissed(dismissed: Set<String>, upcoming: List<MeetingReminderItem>): Set<String> {
        val activeKeys = upcoming.mapTo(HashSet()) { it.key }
        return dismissed.filterTo(HashSet()) { it in activeKeys }
    }

    fun nextAlert(
        upcoming: List<MeetingReminderItem>,
        dismissed: Set<String>,
        pendingSnooze: SnoozeBatch?,
        nowMillis: Long,
    ): NextAlert? {
        val validSnooze = pendingSnooze?.let { batch ->
            val active = batch.items.filter { batch.isTest || it.key !in dismissed }
            if (active.isEmpty() || batch.fireAtMillis < nowMillis - STALE_GRACE_MS) null
            else batch.copy(items = active)
        }

        val snoozedKeys = validSnooze?.items?.mapTo(HashSet()) { it.key }.orEmpty()
        val eligible = upcoming
            .filter { it.key !in dismissed && it.key !in snoozedKeys && it.fireAtMillis >= nowMillis - STALE_GRACE_MS }
            .sortedWith(compareBy<MeetingReminderItem> { it.fireAtMillis }.thenBy { it.startMillis }.thenBy { it.title })

        val scheduled = if (eligible.isEmpty()) null else {
            val firstFire = eligible.first().fireAtMillis
            val cutoff = maxOf(firstFire, nowMillis) + GROUP_WINDOW_MS
            val grouped = eligible.filter { it.fireAtMillis <= cutoff }
            NextAlert.Scheduled(maxOf(firstFire, nowMillis), grouped)
        }

        return when {
            validSnooze == null -> scheduled
            scheduled == null -> NextAlert.Snoozed(validSnooze.copy(fireAtMillis = maxOf(validSnooze.fireAtMillis, nowMillis)))
            validSnooze.fireAtMillis <= scheduled.fireAtMillis ->
                NextAlert.Snoozed(validSnooze.copy(fireAtMillis = maxOf(validSnooze.fireAtMillis, nowMillis)))
            else -> scheduled
        }
    }

    fun nextAutoSnooze(
        items: List<MeetingReminderItem>,
        currentAutoCount: Int,
        isTest: Boolean,
        nowMillis: Long,
    ): SnoozeBatch? {
        val limit = if (isTest) MAX_TEST_AUTO_SNOOZES else MAX_AUTO_SNOOZES
        if (currentAutoCount >= limit) return null
        val remaining = if (isTest) items else items.filter { nowMillis < it.startMillis + PAST_START_AUTO_SNOOZE_LIMIT_MS }
        if (remaining.isEmpty()) return null
        return SnoozeBatch(remaining, nowMillis + SNOOZE_DELAY_MS, currentAutoCount + 1, isTest)
    }

    fun manualSnooze(
        items: List<MeetingReminderItem>,
        isTest: Boolean,
        nowMillis: Long,
    ): SnoozeBatch = SnoozeBatch(items, nowMillis + SNOOZE_DELAY_MS, autoCount = 0, isTest = isTest)

    fun encodeItems(items: List<MeetingReminderItem>): String {
        val arr = JSONArray()
        for (item in items) {
            arr.put(
                JSONObject()
                    .put("k", item.key)
                    .put("t", item.title)
                    .put("l", item.location)
                    .put("s", item.startMillis)
                    .put("m", item.reminderMinutes)
                    .put("f", item.fireAtMillis)
                    .put("j", item.joinUrl),
            )
        }
        return arr.toString()
    }

    fun decodeItems(raw: String): List<MeetingReminderItem> {
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val key = o.optString("k")
                if (key.isEmpty()) return@mapNotNull null
                MeetingReminderItem(
                    key = key,
                    title = o.optString("t").ifBlank { "(无标题)" },
                    location = o.optString("l"),
                    startMillis = o.optLong("s"),
                    reminderMinutes = o.optInt("m"),
                    fireAtMillis = o.optLong("f"),
                    joinUrl = o.optString("j"),
                )
            }
        }.getOrDefault(emptyList())
    }

    fun encodeSnooze(batch: SnoozeBatch?): String {
        if (batch == null) return ""
        return JSONObject()
            .put("f", batch.fireAtMillis)
            .put("c", batch.autoCount)
            .put("test", batch.isTest)
            .put("items", JSONArray(encodeItems(batch.items)))
            .toString()
    }

    fun decodeSnooze(raw: String): SnoozeBatch? {
        if (raw.isBlank()) return null
        return runCatching {
            val o = JSONObject(raw)
            val items = decodeItems(o.optJSONArray("items")?.toString().orEmpty())
            if (items.isEmpty()) return null
            SnoozeBatch(
                items = items,
                fireAtMillis = o.optLong("f"),
                autoCount = o.optInt("c"),
                isTest = o.optBoolean("test"),
            )
        }.getOrNull()
    }
}
