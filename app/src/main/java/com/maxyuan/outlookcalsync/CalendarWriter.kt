package com.maxyuan.outlookcalsync

import android.content.ContentProviderOperation
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.CalendarContract
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Reminders
import java.util.TimeZone

data class SyncStats(val added: Int, val updated: Int, val deleted: Int, val unchanged: Int)

/**
 * Writes Outlook events into source-specific calendars under this app's local account.
 * Category splitting is optional and never mixes events from different sources.
 */
class CalendarWriter(context: Context, private val store: SecureStore) {
    private val cr: ContentResolver = context.contentResolver

    private fun asSyncAdapter(uri: Uri): Uri = uri.buildUpon()
        .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
        .appendQueryParameter(Calendars.ACCOUNT_NAME, OUTLOOK_SYNC_ACCOUNT)
        .appendQueryParameter(Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
        .build()

    private fun ensureCalendar(
        target: LocalCalendarTarget,
        calendars: MutableMap<String, LocalCalendarInfo>,
    ): Long {
        val name = target.name
        calendars[name]?.let { existing ->
            if (existing.displayName != target.displayName) {
                val update = ContentValues().apply {
                    put(Calendars.CALENDAR_DISPLAY_NAME, target.displayName)
                }
                cr.update(asSyncAdapter(ContentUris.withAppendedId(Calendars.CONTENT_URI, existing.id)), update, null, null)
                calendars[name] = existing.copy(displayName = target.displayName)
            }
            return existing.id
        }

        val values = ContentValues().apply {
            put(Calendars.ACCOUNT_NAME, OUTLOOK_SYNC_ACCOUNT)
            put(Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
            put(Calendars.NAME, name)
            put(Calendars.CALENDAR_DISPLAY_NAME, target.displayName)
            put(Calendars.CALENDAR_COLOR, target.color)
            put(Calendars.CALENDAR_ACCESS_LEVEL, Calendars.CAL_ACCESS_OWNER)
            put(Calendars.OWNER_ACCOUNT, OUTLOOK_SYNC_ACCOUNT)
            put(Calendars.IS_PRIMARY, if (name == Buckets.BASE_NAME) 1 else 0)
            put(Calendars.VISIBLE, 1)
            put(Calendars.SYNC_EVENTS, 1)
            put(Calendars.CALENDAR_TIME_ZONE, TimeZone.getDefault().id)
        }
        val uri = cr.insert(asSyncAdapter(Calendars.CONTENT_URI), values)
            ?: error("无法创建本地日历 (系统拒绝)")
        return ContentUris.parseId(uri).also {
            calendars[name] = LocalCalendarInfo(it, name, target.displayName)
        }
    }

    private data class Existing(val eventId: Long, val calendarId: Long, val storedKey: String, val stamp: String)

    private fun loadExisting(
        calendarIds: Collection<Long>,
        routing: CalendarRouting,
    ): Map<String, List<Existing>> {
        val map = HashMap<String, MutableList<Existing>>()
        if (calendarIds.isEmpty()) return map
        val placeholders = calendarIds.joinToString(",") { "?" }
        val args = calendarIds.map(Long::toString).toTypedArray()
        cr.query(
            Events.CONTENT_URI,
            arrayOf(Events._ID, Events.SYNC_DATA1, Events.SYNC_DATA2, Events.CALENDAR_ID),
            "${Events.CALENDAR_ID} IN ($placeholders) AND ${Events.DELETED}=0", args, null
        )?.use {
            while (it.moveToNext()) {
                val storedKey = it.getString(1) ?: continue
                val key = routing.normalizeStoredKey(storedKey) ?: continue
                map.getOrPut(key) { ArrayList() }.add(
                    Existing(it.getLong(0), it.getLong(3), storedKey, it.getString(2) ?: ""),
                )
            }
        } ?: error("无法读取本地日历事件")
        return map
    }

    fun sync(
        sources: List<OutlookCalendar>,
        events: List<OutlookEvent>,
        windowStart: Long,
        windowEnd: Long,
    ): SyncStats {
        val localTimeZoneId = TimeZone.getDefault().id
        val routing = CalendarRouting(sources, events, store.splitByCategory)
        val calendars = loadOutlookCalendars(cr)

        val targetIds = routing.targets.associate { it.name to ensureCalendar(it, calendars) }
        val legacyMergedCalId = calendars[Buckets.BASE_NAME]?.id
        // 也检查旧的合并日历和分类日历，方便移动旧版写进去的已有事件。
        val existing = loadExisting(calendars.values.map { it.id }, routing)
        val incoming = events.associateBy(::eventSyncKey)

        val ops = ArrayList<ContentProviderOperation>()
        var added = 0; var updated = 0; var unchanged = 0; var deleted = 0
        val evUri = asSyncAdapter(Events.CONTENT_URI)
        val remUri = asSyncAdapter(Reminders.CONTENT_URI)

        fun flushBatch() {
            if (ops.isEmpty()) return
            cr.applyBatch(CalendarContract.AUTHORITY, ops)
            ops.clear()
        }

        fun reserve(count: Int) {
            if (ops.size + count > MAX_BATCH_OPS) flushBatch()
        }

        fun deleteEvent(id: Long) {
            reserve(1)
            ops += ContentProviderOperation.newDelete(ContentUris.withAppendedId(evUri, id)).build()
        }

        for ((key, e) in incoming) {
            val target = targetIds.getValue(routing.targetFor(e).name)
            val copies = existing[key].orEmpty()
            val old = copies.firstOrNull { it.calendarId == target && it.storedKey == key }
                ?: copies.firstOrNull { it.calendarId == target }
                ?: copies.firstOrNull()
            val stamp = syncStamp(e, reminderMode, localTimeZoneId)

            if (old != null && old.calendarId == target && old.storedKey == key && old.stamp == stamp) {
                unchanged++
            } else if (old != null && old.calendarId == target) {
                reserve(3)
                ops += ContentProviderOperation.newUpdate(
                    ContentUris.withAppendedId(evUri, old.eventId))
                    .withValues(toValues(target, key, e, localTimeZoneId)).build()
                ops += ContentProviderOperation.newDelete(remUri)
                    .withSelection("${Reminders.EVENT_ID}=?", arrayOf(old.eventId.toString())).build()
                if (writeSystemReminders) addReminder(ops, remUri, e, existingEventId = old.eventId)
                updated++
            } else {
                // 插入事件、提醒和删除旧副本必须留在同一批；回引用的索引是批内索引。
                reserve(3)
                val idx = ops.size
                ops += ContentProviderOperation.newInsert(evUri).withValues(toValues(target, key, e, localTimeZoneId)).build()
                if (writeSystemReminders) {
                    e.reminderMinutes?.let {
                        ops += ContentProviderOperation.newInsert(remUri)
                            .withValueBackReference(Reminders.EVENT_ID, idx)
                            .withValue(Reminders.MINUTES, it)
                            .withValue(Reminders.METHOD, Reminders.METHOD_ALERT).build()
                    }
                }
                if (old != null) {
                    deleteEvent(old.eventId)
                    updated++
                } else {
                    added++
                }
            }
            for (copy in copies) {
                if (copy.eventId == old?.eventId) continue
                deleteEvent(copy.eventId)
                deleted++
            }
        }

        // 只清理本轮已读取来源的落窗口事件，不清理未选来源或窗口外的历史记录。
        for ((key, copies) in existing) {
            if (key in incoming) continue
            val parsed = parseSyncKey(key) ?: continue
            val start = parsed.startMillis
            if (start >= windowStart && start < windowEnd) {
                for (copy in copies) {
                    deleteEvent(copy.eventId)
                    deleted++
                }
                continue
            }
            val baseTarget = routing.baseTargetForKey(key) ?: continue
            if (baseTarget.name == Buckets.BASE_NAME || legacyMergedCalId == null) continue
            val targetCalId = targetIds[baseTarget.name] ?: continue
            val stranded = copies.filter { it.calendarId == legacyMergedCalId }
            if (stranded.isEmpty()) continue
            if (copies.none { it.calendarId == targetCalId }) {
                if (!migrateOutOfWindowEvent(stranded.first().eventId, legacyMergedCalId, targetCalId, key, localTimeZoneId, ops, ::reserve, evUri, remUri)) {
                    continue
                }
                updated++
                for (copy in stranded.drop(1)) {
                    deleteEvent(copy.eventId)
                    deleted++
                }
            } else {
                for (copy in stranded) {
                    deleteEvent(copy.eventId)
                    deleted++
                }
            }
        }

        flushBatch()
        cleanupEmptyCategoryCalendars(calendars, targetIds.keys)
        return SyncStats(added, updated, deleted, unchanged)
    }

    internal fun findUnselectedCalendars(selectedCalendarIds: Set<String>): List<LocalCalendarInfo> {
        if (selectedCalendarIds.isEmpty() && store.knownCalendarIds.isEmpty()) return emptyList()
        val selectedHashes = selectedCalendarIds.mapTo(HashSet(), ::sourceCalendarHash)
        return loadOutlookCalendars(cr).values
            .filter { sourceHashFromCalendarName(it.name)?.let { hash -> hash !in selectedHashes } == true }
            .sortedBy { it.displayName }
    }

    internal fun deleteCalendars(calendarIds: Collection<Long>): Int {
        var removed = 0
        for (id in calendarIds) {
            removed += cr.delete(asSyncAdapter(ContentUris.withAppendedId(Calendars.CONTENT_URI, id)), null, null)
        }
        return removed
    }

    /** 清理所有非主日历对应的系统本地日历（如 Outlook · People Watch），非主日历仅缓存在 App 内。 */
    internal fun deleteNonPrimaryCalendars(): Int {
        val nonPrimaryIds = loadOutlookCalendars(cr)
            .filterKeys { !isPrimaryLocalCalendarName(it) }
            .values
            .map { it.id }
            .distinct()
        return if (nonPrimaryIds.isEmpty()) 0 else deleteCalendars(nonPrimaryIds)
    }

    private fun migrateOutOfWindowEvent(
        oldEventId: Long,
        sourceCalId: Long,
        targetCalId: Long,
        key: String,
        localTimeZoneId: String,
        ops: ArrayList<ContentProviderOperation>,
        reserve: (Int) -> Unit,
        evUri: Uri,
        remUri: Uri,
    ): Boolean {
        val values = cr.query(
            Events.CONTENT_URI,
            arrayOf(
                Events.TITLE, Events.EVENT_LOCATION, Events.DESCRIPTION, Events.AVAILABILITY,
                Events.HAS_ALARM, Events.SYNC_DATA2, Events.ALL_DAY, Events.DTSTART, Events.DTEND,
            ),
            "${Events._ID}=? AND ${Events.CALENDAR_ID}=?",
            arrayOf(oldEventId.toString(), sourceCalId.toString()), null,
        )?.use { c ->
            if (!c.moveToFirst()) return false
            val allDay = c.getInt(6) == 1
            val hasAlarm = c.getInt(4)
            ContentValues().apply {
                put(Events.CALENDAR_ID, targetCalId)
                put(Events.TITLE, c.getString(0) ?: "")
                put(Events.EVENT_LOCATION, c.getString(1) ?: "")
                put(Events.DESCRIPTION, c.getString(2) ?: "")
                put(Events.AVAILABILITY, c.getInt(3))
                put(Events.HAS_ALARM, hasAlarm)
                if (ringEnabled) put(FORCE_REMINDER, if (hasAlarm != 0) 1 else 0)
                put(Events.SYNC_DATA1, key)
                put(Events.SYNC_DATA2, c.getString(5) ?: "")
                put(Events.ALL_DAY, if (allDay) 1 else 0)
                put(Events.EVENT_TIMEZONE, eventTimeZone(allDay, localTimeZoneId))
                put(Events.DTSTART, c.getLong(7))
                if (!c.isNull(8)) put(Events.DTEND, c.getLong(8))
            }
        } ?: return false

        val reminders = ArrayList<Pair<Int, Int>>()
        cr.query(
            Reminders.CONTENT_URI,
            arrayOf(Reminders.MINUTES, Reminders.METHOD),
            "${Reminders.EVENT_ID}=?", arrayOf(oldEventId.toString()), null,
        )?.use { c ->
            while (c.moveToNext()) reminders += c.getInt(0) to c.getInt(1)
        }

        reserve(2 + reminders.size)
        val idx = ops.size
        ops += ContentProviderOperation.newInsert(evUri).withValues(values).build()
        for ((minutes, method) in reminders) {
            ops += ContentProviderOperation.newInsert(remUri)
                .withValueBackReference(Reminders.EVENT_ID, idx)
                .withValue(Reminders.MINUTES, minutes)
                .withValue(Reminders.METHOD, method).build()
        }
        ops += ContentProviderOperation.newDelete(ContentUris.withAppendedId(evUri, oldEventId)).build()
        return true
    }

    private fun cleanupEmptyCategoryCalendars(
        calendars: Map<String, LocalCalendarInfo>,
        activeTargets: Set<String>,
    ) {
        for ((name, info) in calendars) {
            if (name in activeTargets || !isCategoryCalendarName(name)) continue
            val hasEvents = cr.query(
                Events.CONTENT_URI,
                arrayOf(Events._ID),
                "${Events.CALENDAR_ID}=? AND ${Events.DELETED}=0",
                arrayOf(info.id.toString()), null,
            )?.use { it.moveToFirst() } ?: true
            if (!hasEvents) {
                cr.delete(asSyncAdapter(ContentUris.withAppendedId(Calendars.CONTENT_URI, info.id)), null, null)
            }
        }
    }

    private fun addReminder(
        ops: ArrayList<ContentProviderOperation>,
        remUri: Uri,
        e: OutlookEvent,
        existingEventId: Long,
    ) {
        e.reminderMinutes?.let {
            ops += ContentProviderOperation.newInsert(remUri)
                .withValue(Reminders.EVENT_ID, existingEventId)
                .withValue(Reminders.MINUTES, it)
                .withValue(Reminders.METHOD, Reminders.METHOD_ALERT).build()
        }
    }

    private fun toValues(calId: Long, key: String, e: OutlookEvent, localTimeZoneId: String) = ContentValues().apply {
        put(Events.CALENDAR_ID, calId)
        put(Events.TITLE, e.subject)
        put(Events.EVENT_LOCATION, e.location)
        put(Events.DESCRIPTION, e.description)
        put(Events.AVAILABILITY,
            if (e.showAs == "free") Events.AVAILABILITY_FREE else Events.AVAILABILITY_BUSY)
        val hasSystemAlarm = writeSystemReminders && e.reminderMinutes != null
        put(Events.HAS_ALARM, if (hasSystemAlarm) 1 else 0)
        // ColorOS 日历的"响铃"开关, 在 events 表里是私有列 force_reminder (1=响铃, 0=普通通知)。
        // 其它系统没有这一列, 写入会失败, 所以只在开启且确有提醒时才写。
        if (ringEnabled) put(FORCE_REMINDER, if (e.reminderMinutes != null) 1 else 0)
        put(Events.SYNC_DATA1, key)
        put(Events.SYNC_DATA2, syncStamp(e, reminderMode, localTimeZoneId))
        put(Events.ALL_DAY, if (e.isAllDay) 1 else 0)
        put(Events.EVENT_TIMEZONE, eventTimeZone(e.isAllDay, localTimeZoneId))
        put(Events.DTSTART, e.startMillis)
        put(Events.DTEND, e.endMillis)
    }

    private val reminderMode get() = store.reminderMode
    private val ringEnabled get() = reminderMode == ReminderMode.COLOROS_RING
    private val writeSystemReminders get() = reminderMode != ReminderMode.SYSTEM_SILENT_ALARM

    private companion object {
        const val FORCE_REMINDER = "force_reminder"
        const val MAX_BATCH_OPS = 400
    }
}
