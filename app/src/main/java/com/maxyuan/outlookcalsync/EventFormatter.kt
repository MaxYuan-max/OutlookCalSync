package com.maxyuan.outlookcalsync

internal data class FormattedEventText(val subject: String, val description: String)

internal object EventFormatter {
    private const val MAX_FALLBACK_BODY = 4000
    private val trailingPeopleTag = Regex("""\s*\[\??[A-Za-z0-9._-]+(?:\s*(?:,|\|)\s*\??[A-Za-z0-9._-]+)*\]\s*$""")
    private val bulletPrefix = Regex("""^\s*(?:[*\-•]|\d+\.)\s+""")
    private val attendeeReasonSuffix = Regex("""\s*(?:[—–]|\s-\s).*$""")
    private val handleWithFullName = Regex("""^[A-Za-z0-9._-]+\s*\((.+)\)$""")
    private val trailingParenTag = Regex("""\s*\([^()]+\)\s*$""")
    private val machineFooter = Regex("""^pw-id:\S+$""")
    private val htmlBreak = Regex("""(?i)<(?:br\s*/?|/p|/div|/li|/tr)>""")
    private val htmlTag = Regex("""<[^>]+>""")

    fun format(
        rawSubject: String,
        organizerName: String,
        joinUrl: String,
        bodyContent: String,
        bodyIsHtml: Boolean,
        isDefaultCalendar: Boolean,
    ): FormattedEventText {
        val baseSubject = rawSubject.ifEmpty { "(无标题)" }
        if (isDefaultCalendar) {
            return FormattedEventText(baseSubject, defaultDescription(organizerName, joinUrl))
        }

        val plainBody = toPlainText(bodyContent, bodyIsHtml)
        parseStructuredNotes(plainBody)?.let { parsed ->
            val cleanSubject = rawSubject.replace(trailingPeopleTag, "").trim().ifEmpty { baseSubject }
            val blocks = buildList {
                val organizer = parsed.organizer ?: parsed.calendarSource
                if (!organizer.isNullOrBlank()) add("Organizer: $organizer")
                if (parsed.attendees.isNotEmpty()) {
                    add("Attendees:\n" + parsed.attendees.joinToString("\n"))
                }
                if (parsed.maybe.isNotEmpty()) {
                    add("Tentative:\n" + parsed.maybe.joinToString("\n"))
                }
                if (joinUrl.isNotEmpty()) add("Join: $joinUrl")
            }
            return FormattedEventText(cleanSubject, blocks.joinToString("\n\n"))
        }

        val fallback = buildList {
            if (organizerName.isNotEmpty()) add("Organizer: $organizerName")
            if (joinUrl.isNotEmpty()) add("Join: $joinUrl")
            if (plainBody.isNotEmpty()) add(plainBody.take(MAX_FALLBACK_BODY))
        }.joinToString("\n\n")
        return FormattedEventText(baseSubject, fallback)
    }

    private fun defaultDescription(organizerName: String, joinUrl: String): String = buildList {
        if (organizerName.isNotEmpty()) add("Organizer: $organizerName")
        if (joinUrl.isNotEmpty()) add("Join: $joinUrl")
    }.joinToString("\n")

    private enum class Section { NONE, ATTENDEES, MAYBE }

    private data class StructuredNotes(
        val organizer: String?,
        val calendarSource: String?,
        val attendees: List<String>,
        val maybe: List<String>,
    )

    private fun parseStructuredNotes(plainBody: String): StructuredNotes? {
        if (plainBody.isEmpty()) return null
        var matched = false
        var section = Section.NONE
        var organizer: String? = null
        var calendarSource: String? = null
        val attendees = ArrayList<String>()
        val maybe = ArrayList<String>()

        for (rawLine in plainBody.lines()) {
            val line = rawLine.trim().replace("**", "")
            if (line.isEmpty() || machineFooter.matches(line)) continue

            val header = splitHeader(line)
            if (header != null) {
                val (label, value) = header
                when (label.replace(" ", "")) {
                    "会议主题", "会议室/地点", "地点" -> {
                        matched = true
                        section = Section.NONE
                        continue
                    }
                    "组织者/预订人", "组织者" -> {
                        matched = true
                        section = Section.NONE
                        if (value.isNotEmpty()) organizer = value
                        continue
                    }
                    "日历来源" -> {
                        matched = true
                        section = Section.NONE
                        if (value.isNotEmpty()) calendarSource = value
                        continue
                    }
                    "已确认与会者" -> {
                        matched = true
                        section = Section.ATTENDEES
                        if (value.isNotEmpty()) attendees += "- ${cleanItem(value)}"
                        continue
                    }
                    "可能与会者" -> {
                        matched = true
                        section = Section.MAYBE
                        if (value.isNotEmpty()) maybe += "- ${cleanItem(value)}"
                        continue
                    }
                }
            }

            when (section) {
                Section.ATTENDEES -> cleanItem(line).takeIf { it.isNotEmpty() }?.let { attendees += "- $it" }
                Section.MAYBE -> cleanItem(line).takeIf { it.isNotEmpty() }?.let { maybe += "- $it" }
                Section.NONE -> Unit
            }
        }
        if (!matched) return null
        return StructuredNotes(organizer, calendarSource, attendees, maybe)
    }

    private fun splitHeader(line: String): Pair<String, String>? {
        if (bulletPrefix.containsMatchIn(line)) return null
        val idx = line.indexOfAny(charArrayOf('：', ':'))
        if (idx <= 0 || idx > 16) return null
        return line.substring(0, idx).trim() to line.substring(idx + 1).trim()
    }

    private fun cleanItem(line: String): String {
        val base = attendeeReasonSuffix.replace(bulletPrefix.replaceFirst(line, ""), "").trim()
        val fullName = handleWithFullName.matchEntire(base)?.groupValues?.get(1)?.trim() ?: base
        return trailingParenTag.replace(fullName, "").trim().ifEmpty { fullName }
    }

    private fun toPlainText(content: String, isHtml: Boolean): String {
        val text = if (!isHtml) content else htmlTag.replace(htmlBreak.replace(content, "\n"), "")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
        return text.replace("\r\n", "\n").replace('\r', '\n').trim()
    }
}
