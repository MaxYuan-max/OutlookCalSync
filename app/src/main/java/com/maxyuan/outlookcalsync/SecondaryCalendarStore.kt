package com.maxyuan.outlookcalsync

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal data class SecondaryEvent(
    val key: String,
    val calendarName: String,
    val calHash: String,
    val subject: String,
    val startMillis: Long,
    val endMillis: Long,
    val isAllDay: Boolean,
    val location: String,
    val description: String,
    val showAs: String,
    val joinUrl: String = "",
)

internal data class SecondarySnapshot(
    val updatedAtMillis: Long,
    val calendarNames: List<String>,
    val events: List<SecondaryEvent>,
) {
    companion object {
        val EMPTY = SecondarySnapshot(0L, emptyList(), emptyList())
    }
}

internal object SecondaryCalendarPolicy {
    fun fromOutlookEvent(event: OutlookEvent, calendarName: String): SecondaryEvent = SecondaryEvent(
        key = eventSyncKey(event),
        calendarName = calendarName,
        calHash = event.calHash,
        subject = event.subject.ifBlank { "(无标题)" },
        startMillis = event.startMillis,
        endMillis = event.endMillis,
        isAllDay = event.isAllDay,
        location = event.location,
        description = event.description,
        showAs = event.showAs,
        joinUrl = event.joinUrl,
    )

    /**
     * 合并本轮同步的非主日历结果：
     * - 仅保留当前已勾选的非主日历；
     * - 本轮成功拉取的非主日历用新结果覆盖；
     * - 本轮部分失败的非主日历保留上次缓存，避免界面瞬间变空。
     */
    fun mergeSnapshot(
        previous: SecondarySnapshot,
        selectedSecondary: List<OutlookCalendar>,
        succeededSecondary: List<OutlookCalendar>,
        fetchedEvents: List<SecondaryEvent>,
        nowMillis: Long,
    ): SecondarySnapshot {
        val selectedHashes = selectedSecondary.mapTo(HashSet()) { sourceCalendarHash(it.id) }
        val succeededHashes = succeededSecondary.mapTo(HashSet()) { sourceCalendarHash(it.id) }
        val keptFromPrevious = previous.events.filter {
            it.calHash in selectedHashes && it.calHash !in succeededHashes
        }
        val merged = (keptFromPrevious + fetchedEvents)
            .distinctBy { it.key }
            .sortedWith(
                compareBy<SecondaryEvent> { it.startMillis }
                    .thenBy { it.endMillis }
                    .thenBy { it.subject },
            )
        val names = selectedSecondary
            .map { it.displayName.ifBlank { it.name } }
            .filter { it.isNotBlank() }
            .distinct()
            .sorted()
        return SecondarySnapshot(nowMillis, names, merged)
    }

    fun encode(snapshot: SecondarySnapshot): String {
        val names = JSONArray()
        snapshot.calendarNames.forEach { names.put(it) }
        val events = JSONArray()
        for (e in snapshot.events) {
            events.put(
                JSONObject()
                    .put("k", e.key)
                    .put("c", e.calendarName)
                    .put("h", e.calHash)
                    .put("t", e.subject)
                    .put("s", e.startMillis)
                    .put("e", e.endMillis)
                    .put("a", e.isAllDay)
                    .put("l", e.location)
                    .put("d", e.description)
                    .put("w", e.showAs)
                    .put("j", e.joinUrl),
            )
        }
        return JSONObject()
            .put("updatedAt", snapshot.updatedAtMillis)
            .put("calendars", names)
            .put("events", events)
            .toString()
    }

    fun decode(raw: String): SecondarySnapshot {
        if (raw.isBlank()) return SecondarySnapshot.EMPTY
        return runCatching {
            val root = JSONObject(raw)
            val namesArr = root.optJSONArray("calendars")
            val names = if (namesArr == null) emptyList() else {
                (0 until namesArr.length()).mapNotNull { i ->
                    namesArr.optString(i).takeIf { it.isNotBlank() }
                }
            }
            val arr = root.optJSONArray("events")
            val events = if (arr == null) emptyList() else {
                (0 until arr.length()).mapNotNull { i ->
                    val o = arr.optJSONObject(i) ?: return@mapNotNull null
                    val key = o.optString("k")
                    if (key.isEmpty()) return@mapNotNull null
                    SecondaryEvent(
                        key = key,
                        calendarName = o.optString("c"),
                        calHash = o.optString("h"),
                        subject = o.optString("t").ifBlank { "(无标题)" },
                        startMillis = o.optLong("s"),
                        endMillis = o.optLong("e"),
                        isAllDay = o.optBoolean("a"),
                        location = o.optString("l"),
                        description = o.optString("d"),
                        showAs = o.optString("w"),
                        joinUrl = o.optString("j"),
                    )
                }
            }
            SecondarySnapshot(
                updatedAtMillis = root.optLong("updatedAt", 0L),
                calendarNames = names,
                events = events,
            )
        }.getOrDefault(SecondarySnapshot.EMPTY)
    }
}

internal object SecondaryCalendarStore {
    private const val FILE_NAME = "secondary_calendar_cache.json"
    private val fileLock = Any()

    fun load(context: Context): SecondarySnapshot = synchronized(fileLock) {
        val file = File(context.filesDir, FILE_NAME)
        if (!file.isFile) return SecondarySnapshot.EMPTY
        val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull().orEmpty()
        SecondaryCalendarPolicy.decode(text)
    }

    fun save(context: Context, snapshot: SecondarySnapshot) = synchronized(fileLock) {
        val dir = context.filesDir
        val target = File(dir, FILE_NAME)
        val tmp = File(dir, "$FILE_NAME.tmp")
        tmp.writeText(SecondaryCalendarPolicy.encode(snapshot), Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.writeText(SecondaryCalendarPolicy.encode(snapshot), Charsets.UTF_8)
            tmp.delete()
        }
    }
}
