package com.maxyuan.outlookcalsync

import android.content.ContentResolver
import android.provider.CalendarContract
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events

internal const val OUTLOOK_SYNC_ACCOUNT = "OutlookSync"

internal data class LocalCalendarInfo(val id: Long, val name: String, val displayName: String)

/** 只查本应用创建的本地日历，排除设备上的其它日历。 */
internal fun loadOutlookCalendars(resolver: ContentResolver): MutableMap<String, LocalCalendarInfo> {
    val calendars = HashMap<String, LocalCalendarInfo>()
    resolver.query(
        Calendars.CONTENT_URI, arrayOf(Calendars._ID, Calendars.NAME, Calendars.CALENDAR_DISPLAY_NAME),
        "${Calendars.ACCOUNT_NAME}=? AND ${Calendars.ACCOUNT_TYPE}=?",
        arrayOf(OUTLOOK_SYNC_ACCOUNT, CalendarContract.ACCOUNT_TYPE_LOCAL), null,
    )?.use {
        while (it.moveToNext()) {
            val name = it.getString(1) ?: continue
            if (name == Buckets.BASE_NAME || name.startsWith("${Buckets.BASE_NAME}_")) {
                calendars[name] = LocalCalendarInfo(it.getLong(0), name, it.getString(2) ?: "")
            }
        }
    } ?: error("无法读取本地日历")
    return calendars
}

internal fun loadOutlookCalendarIds(resolver: ContentResolver): MutableMap<String, Long> =
    loadOutlookCalendars(resolver).mapValuesTo(HashMap()) { it.value.id }

/** 日历中已导入的记录是最近一次同步过滤后的结果，无须另外向 Outlook 发请求；仅汇总主日历，不包含非主日历。 */
internal fun loadMorningDigest(
    resolver: ContentResolver,
    window: MorningWindow,
    selectedCalendarIds: Set<String>,
): List<MorningEvent> {
    if (selectedCalendarIds.isEmpty()) return emptyList()
    val selectedSources = selectedCalendarIds.mapTo(HashSet(), ::sourceCalendarHash)
    val primaryCalendarIds = loadOutlookCalendars(resolver)
        .filterKeys(::isPrimaryLocalCalendarName)
        .values
        .map { it.id }
        .distinct()
    val result = ArrayList<MorningEvent>()
    for (ids in primaryCalendarIds.chunked(200)) {
        val placeholders = ids.joinToString(",") { "?" }
        val args = ids.map(Long::toString) + listOf(
            window.startMillis.toString(), window.noonMillis.toString(),
            window.allDayEnd.toString(), window.allDayStart.toString(), window.allDayStart.toString(),
        )
        resolver.query(
            Events.CONTENT_URI,
            arrayOf(Events.SYNC_DATA1, Events.TITLE, Events.DTSTART, Events.DTEND, Events.ALL_DAY),
            "${Events.CALENDAR_ID} IN ($placeholders) AND ${Events.DELETED}=0 AND ${Events.SYNC_DATA1} IS NOT NULL AND (" +
                "(${Events.ALL_DAY}=0 AND ${Events.DTSTART}>=? AND ${Events.DTSTART}<?) OR " +
                "(${Events.ALL_DAY}=1 AND ${Events.DTSTART}<? AND (${Events.DTSTART}>=? OR ${Events.DTEND}>?)))",
            args.toTypedArray(), null,
        )?.use {
            while (it.moveToNext()) {
                val key = it.getString(0) ?: continue
                if (it.isNull(2)) continue
                result += MorningEvent(key, it.getString(1).orEmpty(), it.getLong(2), it.getLong(3), it.getInt(4) == 1)
            }
        } ?: error("无法读取本地日历事件")
    }
    return window.eventsForDigest(result, selectedSources)
}
