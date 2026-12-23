package com.maxyuan.outlookcalsync

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** One palette for native views and WebView chrome. */
internal class MailColors(night: Boolean) {
    val paper = if (night) "#111821" else "#FFFFFF"
    val ink = if (night) "#EFF4FC" else "#152238"
    val secondary = if (night) "#B1BED0" else "#52627A"
    val muted = if (night) "#99A9BE" else "#65758B"
    val rule = if (night) "#293645" else "#E5EAF1"
    val wash = if (night) "#1E2937" else "#F2F5F9"
    val accent = if (night) "#8BB9FF" else "#175AD4"
    val selectedBg = if (night) "#203957" else "#E8F0FF"
    val danger = if (night) "#FFA69E" else "#B93738"
}

/** Shared by native list rows and the sandboxed HTML reader. */
internal object MailPresentation {
    private val light = listOf(
        "#DBE9FF" to "#2055AC", "#CFF2EC" to "#006F66", "#EBE3FF" to "#6843AB",
        "#FFE6D4" to "#994921", "#DFF1D7" to "#356A2A", "#FBE0EA" to "#A03360",
    )
    private val dark = listOf(
        "#193659" to "#AACFFF", "#113F40" to "#83E3D7", "#362B55" to "#D1B9FF",
        "#4B3025" to "#FFC393", "#253E2E" to "#A9E3AC", "#49263E" to "#FFB3D1",
    )
    private val parts = Regex("[\\s,]+")
    private val clock = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
    private val day = DateTimeFormatter.ofPattern("M月d日", Locale.ROOT)
    private val fullDay = DateTimeFormatter.ofPattern("yyyy年M月d日", Locale.ROOT)

    fun avatarColors(name: String, night: Boolean): Pair<String, String> {
        val swatches = if (night) dark else light
        return swatches[Math.floorMod(name.trim().hashCode(), swatches.size)]
    }

    fun initials(name: String): String {
        val words = name.substringBefore('@').substringBefore('(').trim()
            .split(parts).filter(String::isNotEmpty)
        val first = words.firstOrNull() ?: return "?"
        fun initial(word: String) = word.substring(0, word.offsetByCodePoints(0, 1))
        return (initial(first) + if (words.size > 1) initial(words.last()) else "").uppercase(Locale.ROOT)
    }

    fun dateLabel(millis: Long, today: LocalDate, zone: ZoneId): String {
        if (millis <= 0) return "较早"
        val date = Instant.ofEpochMilli(millis).atZone(zone).toLocalDate()
        return when (date) {
            today -> "今天"
            today.minusDays(1) -> "昨天"
            else -> date.format(if (date.year == today.year) day else fullDay)
        }
    }

    fun time(millis: Long, zone: ZoneId): String =
        if (millis > 0) Instant.ofEpochMilli(millis).atZone(zone).format(clock) else ""

    // Single-message mode uses the same layout and actions, but never expands to a whole thread.
    fun rows(
        pool: List<CachedMailMessage>, state: MailReadState, folder: String?,
        unread: Boolean, query: String, grouped: Boolean,
    ): List<MailThread> {
        if (grouped) return MailPolicy.groupIntoThreads(pool, state, folder, unread, query)
        return MailPolicy.filterMessages(pool, state, folder, unread, query)
            .sortedByDescending { it.receivedMillis }
            .map { MailThread(it.id, listOf(it), if (MailPolicy.isEffectivelyRead(it, state)) 0 else 1) }
    }
}
