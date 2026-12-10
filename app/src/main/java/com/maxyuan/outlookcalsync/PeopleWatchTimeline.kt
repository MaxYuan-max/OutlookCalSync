package com.maxyuan.outlookcalsync

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

internal data class EventPeople(
    val organizer: String,
    val attendees: List<String>,
    val tentative: List<String>,
) {
    val allNames: List<String>
        get() = buildList {
            if (organizer.isNotBlank()) add(organizer)
            addAll(attendees)
            addAll(tentative)
        }.distinct()
}

internal data class DayAgenda(
    val date: LocalDate,
    val allDay: List<SecondaryEvent>,
    val timed: List<TimelineBlock>,
) {
    val totalCount: Int get() = allDay.size + timed.size
}

internal data class TimelineBlock(
    val event: SecondaryEvent,
    val people: EventPeople,
    val startMinute: Int,
    val endMinute: Int,
    val columnIndex: Int,
    val columnSpan: Int,
    val columnCount: Int,
    val colorIndex: Int,
)

internal object PeopleWatchTimeline {
    const val MIN_BLOCK_MINUTES = 25
    const val MINUTES_PER_DAY = 24 * 60
    private val timeFormat = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
    private val unknownTitlePatterns = setOf("未知会议", "(无标题)")

    fun isUnknownMeeting(event: SecondaryEvent): Boolean =
        event.subject.trim() in unknownTitlePatterns

    fun extractPeople(event: SecondaryEvent): EventPeople {
        var organizer = ""
        val attendees = ArrayList<String>()
        val tentative = ArrayList<String>()
        var section = 0 // 0=none, 1=attendees, 2=tentative
        for (raw in event.description.lines()) {
            val line = raw.trim()
            if (line.isEmpty()) {
                section = 0
                continue
            }
            when {
                line.startsWith("Organizer:", ignoreCase = true) -> {
                    organizer = line.substringAfter(':').trim()
                    section = 0
                }
                line.equals("Attendees:", ignoreCase = true) -> section = 1
                line.equals("Tentative:", ignoreCase = true) -> section = 2
                line.startsWith("- ") -> {
                    val name = line.removePrefix("- ").trim()
                    if (name.isNotEmpty()) {
                        if (section == 1) attendees += name else if (section == 2) tentative += name
                    }
                }
            }
        }
        return EventPeople(organizer, attendees.distinct(), tentative.distinct())
    }

    fun frequentPeople(events: List<SecondaryEvent>, limit: Int = 12): List<String> {
        val counts = HashMap<String, Int>()
        for (e in events) {
            for (name in extractPeople(e).allNames) {
                counts[name] = (counts[name] ?: 0) + 1
            }
        }
        return counts.entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .take(limit)
            .map { it.key }
    }

    fun matchesFilter(
        event: SecondaryEvent,
        query: String,
        personFilter: String?,
        hideUnknown: Boolean,
    ): Boolean {
        if (hideUnknown && isUnknownMeeting(event)) return false
        if (!personFilter.isNullOrBlank()) {
            val people = extractPeople(event)
            val hitPerson = people.allNames.any { it.equals(personFilter, ignoreCase = true) } ||
                event.description.contains(personFilter, ignoreCase = true) ||
                event.subject.contains(personFilter, ignoreCase = true)
            if (!hitPerson) return false
        }
        val q = query.trim()
        if (q.isNotEmpty()) {
            val hitQuery = event.subject.contains(q, ignoreCase = true) ||
                event.location.contains(q, ignoreCase = true) ||
                event.description.contains(q, ignoreCase = true) ||
                event.calendarName.contains(q, ignoreCase = true)
            if (!hitQuery) return false
        }
        return true
    }

    fun eventsOnDate(
        events: List<SecondaryEvent>,
        date: LocalDate,
        zone: ZoneId,
        query: String = "",
        personFilter: String? = null,
        hideUnknown: Boolean = false,
    ): List<SecondaryEvent> {
        val dayStart = date.atStartOfDay(zone).toInstant().toEpochMilli()
        val dayEnd = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val allDayStart = date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        val allDayEnd = date.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        return events.filter { e ->
            if (!matchesFilter(e, query, personFilter, hideUnknown)) return@filter false
            if (e.isAllDay) {
                e.startMillis < allDayEnd && (e.startMillis >= allDayStart || e.endMillis > allDayStart)
            } else {
                val effectiveEnd = maxOf(e.endMillis, e.startMillis + 60_000L)
                e.startMillis < dayEnd && effectiveEnd > dayStart
            }
        }
    }

    fun buildDayAgenda(
        events: List<SecondaryEvent>,
        date: LocalDate,
        zone: ZoneId,
        query: String = "",
        personFilter: String? = null,
        hideUnknown: Boolean = false,
        paletteSize: Int = 8,
    ): DayAgenda {
        val dayEvents = eventsOnDate(events, date, zone, query, personFilter, hideUnknown)
        val allDay = dayEvents.filter { it.isAllDay }.sortedBy { it.subject }
        val timed = layoutTimedBlocks(dayEvents.filter { !it.isAllDay }, date, zone, paletteSize)
        return DayAgenda(date, allDay, timed)
    }

    /** 将同一天内的定时日程按重叠连通分量进行并排分列，并在右侧无冲突时自动扩宽。 */
    fun layoutTimedBlocks(
        timedEvents: List<SecondaryEvent>,
        date: LocalDate,
        zone: ZoneId,
        paletteSize: Int = 8,
    ): List<TimelineBlock> {
        if (timedEvents.isEmpty()) return emptyList()
        val dayStart = date.atStartOfDay(zone).toInstant().toEpochMilli()
        val dayEnd = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()

        data class RawSlot(
            val event: SecondaryEvent,
            val people: EventPeople,
            val startMin: Int,
            val endMin: Int,
            val layoutEndMin: Int,
        )

        val slots = timedEvents.map { e ->
            val clampedStart = maxOf(e.startMillis, dayStart)
            val clampedEnd = minOf(maxOf(e.endMillis, e.startMillis), dayEnd)
            val startMin = ((clampedStart - dayStart) / 60_000L).toInt().coerceIn(0, MINUTES_PER_DAY - 1)
            val rawEndMin = ((clampedEnd - dayStart) / 60_000L).toInt().coerceIn(startMin + 1, MINUTES_PER_DAY)
            val layoutEndMin = maxOf(rawEndMin, startMin + MIN_BLOCK_MINUTES).coerceAtMost(MINUTES_PER_DAY)
            RawSlot(e, extractPeople(e), startMin, rawEndMin, layoutEndMin)
        }.sortedWith(
            compareBy<RawSlot> { it.startMin }
                .thenByDescending { it.layoutEndMin }
                .thenBy { it.event.subject },
        )

        val out = ArrayList<TimelineBlock>(slots.size)
        var clusterStart = 0
        while (clusterStart < slots.size) {
            var clusterEnd = clusterStart + 1
            var maxEnd = slots[clusterStart].layoutEndMin
            while (clusterEnd < slots.size && slots[clusterEnd].startMin < maxEnd) {
                maxEnd = maxOf(maxEnd, slots[clusterEnd].layoutEndMin)
                clusterEnd++
            }

            val cluster = slots.subList(clusterStart, clusterEnd)
            val colEndTimes = ArrayList<Int>()
            val assignedCols = IntArray(cluster.size)
            for (i in cluster.indices) {
                val slot = cluster[i]
                var chosen = -1
                for (c in colEndTimes.indices) {
                    if (colEndTimes[c] <= slot.startMin) {
                        chosen = c
                        colEndTimes[c] = slot.layoutEndMin
                        break
                    }
                }
                if (chosen < 0) {
                    chosen = colEndTimes.size
                    colEndTimes += slot.layoutEndMin
                }
                assignedCols[i] = chosen
            }

            val colCount = colEndTimes.size
            for (i in cluster.indices) {
                val slot = cluster[i]
                val col = assignedCols[i]
                var span = 1
                while (col + span < colCount) {
                    val targetCol = col + span
                    val blocked = cluster.indices.any { j ->
                        assignedCols[j] == targetCol &&
                            cluster[j].startMin < slot.layoutEndMin &&
                            cluster[j].layoutEndMin > slot.startMin
                    }
                    if (blocked) break
                    span++
                }
                val colorSeed = slot.people.organizer.ifBlank {
                    slot.people.attendees.firstOrNull() ?: slot.event.subject
                }
                out += TimelineBlock(
                    event = slot.event,
                    people = slot.people,
                    startMinute = slot.startMin,
                    endMinute = slot.endMin,
                    columnIndex = col,
                    columnSpan = span,
                    columnCount = colCount,
                    colorIndex = colorIndexFor(colorSeed, paletteSize),
                )
            }
            clusterStart = clusterEnd
        }
        return out
    }

    fun formatTimeRange(event: SecondaryEvent, zone: ZoneId): String {
        if (event.isAllDay) return "全天"
        val s = Instant.ofEpochMilli(event.startMillis).atZone(zone).toLocalTime().format(timeFormat)
        val e = Instant.ofEpochMilli(event.endMillis).atZone(zone).toLocalTime().format(timeFormat)
        return "$s - $e"
    }

    fun briefPeopleLabel(people: EventPeople): String {
        val primary = people.organizer.ifBlank { people.attendees.firstOrNull().orEmpty() }
        val others = (people.allNames.size - if (primary.isNotEmpty()) 1 else 0).coerceAtLeast(0)
        return when {
            primary.isEmpty() -> ""
            others > 0 -> "$primary 等 ${others + 1} 人"
            else -> primary
        }
    }

    fun colorIndexFor(seed: String, paletteSize: Int): Int {
        if (paletteSize <= 1) return 0
        var h = 0x811c9dc5.toInt()
        for (b in seed.lowercase(Locale.ROOT).toByteArray(Charsets.UTF_8)) {
            h = h xor b.toInt()
            h *= 0x01000193
        }
        return Math.floorMod(h, paletteSize)
    }
}
