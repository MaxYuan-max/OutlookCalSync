package com.maxyuan.outlookcalsync

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs

internal data class ConversationRenderInput(
    val messages: List<CachedMailMessage>,
    val bodiesById: Map<String, MailBody>,
    val attachmentsById: Map<String, List<MailAttachmentMeta>>,
    val cidMapsById: Map<String, Map<String, String>>,
    val initiallyExpandedIds: Set<String>,
    val targetMessageId: String,
    val expandAllOverride: Boolean?, // null = default, true = all open, false = only latest open
    val isNightTheme: Boolean,
    val darkHtmlBody: Boolean,
    val sentFolderId: String = "",
    val zone: ZoneId = ZoneId.systemDefault(),
    val today: LocalDate = LocalDate.now(zone),
)

internal sealed class ThreadRenderSegment {
    data class Single(val index: Int, val expanded: Boolean) : ThreadRenderSegment()
    data class CollapsedStack(val indices: List<Int>) : ThreadRenderSegment()
}

internal object MailConversationRenderer {
    private val SCRIPT_TAG = Regex("""<script\b[^>]*>[\s\S]*?</script>""", RegexOption.IGNORE_CASE)
    private val NOSCRIPT_TAG = Regex("""<noscript\b[^>]*>[\s\S]*?</noscript>""", RegexOption.IGNORE_CASE)
    private val DANGEROUS_PAIRED = Regex("""<(iframe|object|embed|form|title)\b[^>]*>[\s\S]*?</\1>""", RegexOption.IGNORE_CASE)
    private val DANGEROUS_SINGLE = Regex("""<(iframe|object|embed|base|meta|link)\b[^>]*/?>""", RegexOption.IGNORE_CASE)
    private val STYLE_BLOCK = Regex("""<style\b[^>]*>([\s\S]*?)</style>""", RegexOption.IGNORE_CASE)
    private val INLINE_EVENT_ATTR = Regex("""\s+on[a-z]+\s*=\s*("[^"]*"|'[^']*'|[^\s>]+)""", RegexOption.IGNORE_CASE)
    private val CUSTOM_SCHEME_ATTR = Regex("""\b(href|src)\s*=\s*(['"])\s*(javascript|vbscript|outlook-att|outlook-web):""", RegexOption.IGNORE_CASE)
    private val BODY_OPEN = Regex("""<body\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val BODY_CLOSE = Regex("""</body>""", RegexOption.IGNORE_CASE)
    private val HTML_TAG_STRIP = Regex("""<[^>]+>""")
    private val TRAILING_EMPTY_BREAKS = Regex("""(?:<div\b[^>]*>\s*(?:<br\s*/?>|&nbsp;|\s)*</div>|<p\b[^>]*>\s*(?:<br\s*/?>|&nbsp;|\s)*</p>|<br\s*/?>|\s)+$""", RegexOption.IGNORE_CASE)

    // Modern Outlook (Mobile / New Outlook / OWA / Mac, including Exchange x_ prefixes),
    // Outlook Desktop Word-HTML, Gmail, and Apple Mail quote markers
    private val HTML_QUOTE_MARKERS = listOf(
        Regex("""<div\b[^>]*\bid\s*=\s*['"]?(?:x_)*mail-editor-reference-message-(?:container|body)['"]?[^>]*>""", RegexOption.IGNORE_CASE),
        Regex("""<div\b[^>]*\bclass\s*=\s*['"][^'"]*ms-outlook-mobile-reference-message[^'"]*['"][^>]*>""", RegexOption.IGNORE_CASE),
        Regex("""<div\b[^>]*\bid\s*=\s*['"]?(?:x_)*appendonsend['"]?[^>]*>""", RegexOption.IGNORE_CASE),
        Regex("""<div\b[^>]*\bid\s*=\s*['"]?(?:x_)*divRplyFwdMsg['"]?[^>]*>""", RegexOption.IGNORE_CASE),
        Regex("""<div\b[^>]*\bid\s*=\s*['"]?(?:x_)*OLK_SRC_BODY_SECTION['"]?[^>]*>""", RegexOption.IGNORE_CASE),
        Regex("""<div\b[^>]*\bstyle\s*=\s*['"][^'"]*border-top\s*:\s*solid\s+#(?:E1E1E1|B5C4DF|CCCCCC|D4D4D4)[^'"]*['"][^>]*>""", RegexOption.IGNORE_CASE),
        Regex("""<div\b[^>]*\bstyle\s*=\s*['"][^'"]*border-style\s*:\s*solid\s+none\s+none[^'"]*border-color\s*:\s*(?:#(?:B5C4DF|E1E1E1)|rgb\(\s*181\s*,\s*196\s*,\s*223\s*\))[^'"]*['"][^>]*>""", RegexOption.IGNORE_CASE),
        Regex("""<div\b[^>]*\bclass\s*=\s*['"][^'"]*gmail_quote[^'"]*['"][^>]*>""", RegexOption.IGNORE_CASE),
        Regex("""<div\b[^>]*\bclass\s*=\s*['"][^'"]*OutlookMessageHeader[^'"]*['"][^>]*>""", RegexOption.IGNORE_CASE),
        Regex("""<hr\b[^>]*/?>\s*(?:<div\b[^>]*>\s*)?(?:<font\b[^>]*>\s*)?(?:<b\b[^>]*>\s*)?(?:From|发件人)\s*[:：]""", RegexOption.IGNORE_CASE),
        Regex("""<div\b[^>]*>\s*<b>\s*(?:From|发件人)\s*[:：]\s*</b>[\s\S]{1,350}?<b>\s*(?:Sent|Date|发送时间|日期)\s*[:：]\s*</b>""", RegexOption.IGNORE_CASE),
        Regex("""<blockquote\b[^>]*>""", RegexOption.IGNORE_CASE),
    )

    private val TEXT_QUOTE_MARKERS = listOf(
        Regex("""(?m)^-{2,}\s*(?:Original Message|原始邮件|Forwarded message)\s*-{2,}\s*$""", RegexOption.IGNORE_CASE),
        Regex("""(?m)^_{5,}\s*\r?\n(?:From|发件人)\s*[:：]""", RegexOption.IGNORE_CASE),
        Regex("""(?m)^(?:From|发件人)\s*[:：].+\r?\n(?:Sent|Date|发送时间|日期)\s*[:：]""", RegexOption.IGNORE_CASE),
        Regex("""(?m)^On\s+.+wrote:\s*$"""),
        Regex("""(?m)^在\s+.+写道[:：]\s*$"""),
    )

    private val CSS_COLOR_DECL = Regex("""(?<![a-zA-Z-])(color)\s*:\s*([^;"'<}]+)""", RegexOption.IGNORE_CASE)
    private val CSS_BG_DECL = Regex("""(?<![a-zA-Z-])(background-color|background)\s*:\s*([^;"'<}]+)""", RegexOption.IGNORE_CASE)
    private val ATTR_STYLE = Regex("""(\bstyle\s*=\s*)(["'])([\s\S]*?)(\2)""", RegexOption.IGNORE_CASE)
    private val ATTR_COLOR = Regex("""(\bcolor\s*=\s*)(["'])([^"']+)(\2)""", RegexOption.IGNORE_CASE)
    private val ATTR_BGCOLOR = Regex("""(\bbgcolor\s*=\s*)(["'])([^"']+)(\2)""", RegexOption.IGNORE_CASE)
    private val HEX_COLOR = Regex("""^#([0-9a-fA-F]{3}|[0-9a-fA-F]{6})$""")
    private val RGB_COLOR = Regex("""^rgba?\(\s*(\d{1,3})\s*,\s*(\d{1,3})\s*,\s*(\d{1,3})(?:\s*,\s*[\d.]+)?\s*\)$""", RegexOption.IGNORE_CASE)

    private val AVATAR_COLORS_DARK = listOf(
        "#132A3A" to "#93C5FD",
        "#112D2B" to "#5EEAD4",
        "#261E3A" to "#C4B5FD",
        "#332414" to "#FDBA74",
        "#172D1F" to "#86EFAC",
        "#341A29" to "#F9A8D4",
    )

    private val AVATAR_COLORS_LIGHT = listOf(
        "#DBEAFE" to "#1D4ED8",
        "#CCFBF1" to "#0F766E",
        "#EDE9FE" to "#6D28D9",
        "#FFEDD5" to "#C2410C",
        "#DCFCE7" to "#15803D",
        "#FCE7F3" to "#BE185D",
    )

    fun hasAnyRemoteImages(messages: List<CachedMailMessage>, bodiesById: Map<String, MailBody>): Boolean =
        messages.any { m ->
            val b = bodiesById[m.id]
            b != null && (
                (b.contentType.equals("html", ignoreCase = true) && MailPolicy.hasRemoteImages(b.content)) ||
                    (b.uniqueContentType.equals("html", ignoreCase = true) && MailPolicy.hasRemoteImages(b.uniqueContent))
                )
        }

    fun hasAnyHtmlBody(messages: List<CachedMailMessage>, bodiesById: Map<String, MailBody>): Boolean =
        messages.any { m ->
            val b = bodiesById[m.id]
            b != null && (b.contentType.equals("html", ignoreCase = true) || b.uniqueContentType.equals("html", ignoreCase = true))
        }

    /**
     * 规划长对话分段：首封邮件保持单行折叠作为上下文，中间连续 >= 2 封已折叠历史自动归并为折叠堆叠条，
     * 未读与最新邮件默认展开；“全部展开”时直接逐封展开。
     */
    internal fun planSegments(
        messages: List<CachedMailMessage>,
        initiallyExpandedIds: Set<String>,
        targetMessageId: String,
        expandAllOverride: Boolean?,
    ): List<ThreadRenderSegment> {
        if (messages.isEmpty()) return emptyList()
        val isMulti = messages.size > 1
        val openFlags = BooleanArray(messages.size) { idx ->
            val msg = messages[idx]
            when (expandAllOverride) {
                true -> true
                false -> idx == messages.lastIndex
                null -> !isMulti || idx == messages.lastIndex || msg.id == targetMessageId || msg.id in initiallyExpandedIds
            }
        }
        val segments = ArrayList<ThreadRenderSegment>()
        var i = 0
        while (i < messages.size) {
            if (openFlags[i]) {
                segments += ThreadRenderSegment.Single(i, expanded = true)
                i++
            } else if (i == 0) {
                segments += ThreadRenderSegment.Single(0, expanded = false)
                i++
            } else {
                val start = i
                while (i < messages.size && !openFlags[i]) i++
                val count = i - start
                if (count >= 2) {
                    segments += ThreadRenderSegment.CollapsedStack((start until i).toList())
                } else {
                    segments += ThreadRenderSegment.Single(start, expanded = false)
                }
            }
        }
        return segments
    }

    /** 提取正文并移除脚本/危险标签；剥离 Word-HTML 注释并通过 CSS @scope 隔离每封邮件内部样式。 */
    fun sanitizeEmailHtml(rawHtml: String, scopeClass: String, adaptDark: Boolean = false): String {
        val scopedStyles = StringBuilder()
        for (match in STYLE_BLOCK.findAll(rawHtml)) {
            var css = match.groupValues[1]
                .replace("<!--", "")
                .replace("-->", "")
                .replace(Regex("""(?i)\b(html|body)\b"""), ".$scopeClass")
                .trim()
            if (adaptDark && css.isNotEmpty()) {
                css = adaptCssForDarkSurface(css)
            }
            if (css.isNotEmpty()) {
                scopedStyles.append("<style>@scope (.$scopeClass) { $css }</style>")
            }
        }

        val bodyOpenMatch = BODY_OPEN.find(rawHtml)
        val inner = if (bodyOpenMatch != null) {
            val afterOpen = rawHtml.substring(bodyOpenMatch.range.last + 1)
            val closeMatch = BODY_CLOSE.find(afterOpen)
            if (closeMatch != null) afterOpen.substring(0, closeMatch.range.first) else afterOpen
        } else {
            rawHtml
        }

        var cleaned = inner
            .replace(SCRIPT_TAG, "")
            .replace(NOSCRIPT_TAG, "")
            .replace(STYLE_BLOCK, "")
            .replace(DANGEROUS_PAIRED, "")
            .replace(DANGEROUS_SINGLE, "")
            .replace(INLINE_EVENT_ATTR, "")
            .replace(CUSTOM_SCHEME_ATTR) { "${it.groupValues[1]}=${it.groupValues[2]}#" }
            .trim()

        if (adaptDark) {
            cleaned = adaptHtmlAttributesForDarkSurface(cleaned)
        }

        return if (scopedStyles.isNotEmpty()) "$scopedStyles$cleaned" else cleaned
    }

    /** 深色模式智能适配：仅将深黑/深灰文字提亮为浅灰、纯白背景改为透明，保留彩色重点与原始图片。 */
    internal fun adaptHtmlAttributesForDarkSurface(html: String): String {
        var out = ATTR_STYLE.replace(html) { m ->
            "${m.groupValues[1]}${m.groupValues[2]}${adaptCssForDarkSurface(m.groupValues[3])}${m.groupValues[4]}"
        }
        out = ATTR_COLOR.replace(out) { m ->
            val remapped = remapTextColorForDark(m.groupValues[3])
            if (remapped != null) "${m.groupValues[1]}${m.groupValues[2]}$remapped${m.groupValues[4]}" else m.value
        }
        out = ATTR_BGCOLOR.replace(out) { m ->
            val remapped = remapBgColorForDark(m.groupValues[3])
            if (remapped != null) "${m.groupValues[1]}${m.groupValues[2]}$remapped${m.groupValues[4]}" else m.value
        }
        return out
    }

    private fun adaptCssForDarkSurface(css: String): String {
        val withText = CSS_COLOR_DECL.replace(css) { m ->
            val prop = m.groupValues[1]
            val rawVal = m.groupValues[2]
            val important = rawVal.contains("!important", ignoreCase = true)
            val cleaned = rawVal.replace(Regex("!important", RegexOption.IGNORE_CASE), "").trim()
            val remapped = remapTextColorForDark(cleaned)
            if (remapped != null) "$prop:$remapped${if (important) " !important" else ""}" else m.value
        }
        return CSS_BG_DECL.replace(withText) { m ->
            val prop = m.groupValues[1]
            val rawVal = m.groupValues[2]
            val important = rawVal.contains("!important", ignoreCase = true)
            val cleaned = rawVal.replace(Regex("!important", RegexOption.IGNORE_CASE), "").trim()
            val remapped = remapBgColorForDark(cleaned)
            if (remapped != null) "$prop:$remapped${if (important) " !important" else ""}" else m.value
        }
    }

    private fun remapTextColorForDark(raw: String): String? {
        val lower = raw.trim().lowercase(Locale.ROOT)
        if (lower == "black" || lower == "windowtext") return "#E5E7EB"
        val rgb = parseRgb(lower) ?: return null
        val (r, g, b) = rgb
        val lum = (0.299 * r + 0.587 * g + 0.114 * b) / 255.0
        val sat = maxOf(r, g, b) - minOf(r, g, b)
        return when {
            lum < 0.34 && sat < 55 -> "#E5E7EB"
            lum < 0.42 && b > r + 45 && b >= g -> "#6CB4FF" // dark Outlook/Word link blue -> vivid dark-mode blue
            else -> null
        }
    }

    private fun remapBgColorForDark(raw: String): String? {
        val lower = raw.trim().lowercase(Locale.ROOT)
        if (lower == "white") return "transparent"
        val rgb = parseRgb(lower) ?: return null
        val (r, g, b) = rgb
        val lum = (0.299 * r + 0.587 * g + 0.114 * b) / 255.0
        val sat = maxOf(r, g, b) - minOf(r, g, b)
        return when {
            lum > 0.90 && sat < 25 -> "transparent"
            lum > 0.78 && sat < 35 -> "#1C2129"
            else -> null
        }
    }

    private fun parseRgb(lower: String): Triple<Int, Int, Int>? {
        HEX_COLOR.matchEntire(lower)?.let { m ->
            val h = m.groupValues[1]
            return if (h.length == 3) {
                Triple(
                    "${h[0]}${h[0]}".toInt(16),
                    "${h[1]}${h[1]}".toInt(16),
                    "${h[2]}${h[2]}".toInt(16),
                )
            } else {
                Triple(
                    h.substring(0, 2).toInt(16),
                    h.substring(2, 4).toInt(16),
                    h.substring(4, 6).toInt(16),
                )
            }
        }
        RGB_COLOR.matchEntire(lower)?.let { m ->
            val r = m.groupValues[1].toIntOrNull()?.coerceIn(0, 255) ?: return null
            val g = m.groupValues[2].toIntOrNull()?.coerceIn(0, 255) ?: return null
            val b = m.groupValues[3].toIntOrNull()?.coerceIn(0, 255) ?: return null
            return Triple(r, g, b)
        }
        return null
    }

    /** 将回复中的历史引用内容折叠拆分为 (当前正文, 被引用历史)。若前方无实质内容则不折叠。 */
    fun splitQuotedHtml(sanitizedBodyHtml: String): Pair<String, String> {
        var bestIdx = -1
        for (pattern in HTML_QUOTE_MARKERS) {
            val match = pattern.find(sanitizedBodyHtml) ?: continue
            if (match.range.first > 0 && (bestIdx < 0 || match.range.first < bestIdx)) {
                bestIdx = match.range.first
            }
        }
        if (bestIdx <= 0) return sanitizedBodyHtml to ""
        val main = sanitizedBodyHtml.substring(0, bestIdx).trim().replace(TRAILING_EMPTY_BREAKS, "").trim()
        val mainPlain = plainTextLength(main)
        if (mainPlain < 2 && !main.contains("<img", ignoreCase = true)) {
            return sanitizedBodyHtml to ""
        }
        val quoted = sanitizedBodyHtml.substring(bestIdx).trim()
        return main to quoted
    }

    fun splitQuotedText(rawText: String): Pair<String, String> {
        var bestIdx = -1
        for (pattern in TEXT_QUOTE_MARKERS) {
            val match = pattern.find(rawText) ?: continue
            if (match.range.first > 0 && (bestIdx < 0 || match.range.first < bestIdx)) {
                bestIdx = match.range.first
            }
        }
        if (bestIdx <= 0) return rawText to ""
        val main = rawText.substring(0, bestIdx).trimEnd()
        if (main.trim().length < 2) return rawText to ""
        val quoted = rawText.substring(bestIdx).trimStart()
        return main to quoted
    }

    fun renderConversationHtml(input: ConversationRenderInput): String {
        val msgs = input.messages
        if (msgs.isEmpty()) return ""

        val dark = input.isNightTheme
        val adaptDarkBody = dark && input.darkHtmlBody
        val surfaceBg = if (dark) "#121417" else "#FFFFFF"
        val subtleBg = if (dark) "#1A1E24" else "#F5F7FA"
        val stackBg = if (dark) "#181C22" else "#F8FAFC"
        val divider = if (dark) "#242933" else "#E5E7EB"
        val textPrimary = if (dark) "#F3F4F6" else "#111827"
        val textSecondary = if (dark) "#9CA3AF" else "#4B5563"
        val textMuted = if (dark) "#6B7280" else "#8B95A5"
        val accent = if (dark) "#6CB4FF" else "#0078D4"
        val chipBg = if (dark) "#222730" else "#EFF3F8"
        val sentPillBg = if (dark) "#162A3E" else "#E6F2FB"
        val sentPillFg = if (dark) "#7CC4FA" else "#0067B8"
        val htmlSurfaceBg = if (adaptDarkBody) "#121417" else "#FFFFFF"
        val htmlSurfaceFg = if (adaptDarkBody) "#E5E7EB" else "#111827"
        val htmlBandStyle = if (dark && !adaptDarkBody) {
            "border-top:1px solid $divider;border-bottom:1px solid $divider;margin:4px 0 6px 0;padding:10px 16px;"
        } else {
            "padding:4px 16px 10px 16px;"
        }
        val avatarPalette = if (dark) AVATAR_COLORS_DARK else AVATAR_COLORS_LIGHT

        val subject = msgs.first().subject.ifBlank { msgs.last().subject }
        val isMulti = msgs.size > 1
        val highImp = msgs.any { it.importance.equals("high", ignoreCase = true) }
        val flagged = msgs.any { it.isFlagged }
        val segments = planSegments(msgs, input.initiallyExpandedIds, input.targetMessageId, input.expandAllOverride)

        val sb = StringBuilder(8192)
        sb.append(
            """
            <!DOCTYPE html>
            <html>
            <head>
            <meta charset="utf-8">
            <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=3.0">
            <style>
              * { box-sizing: border-box; }
              html, body {
                margin: 0;
                padding: 0;
                width: 100%;
                overflow-x: hidden;
                background: $surfaceBg;
                color: $textPrimary;
                font-family: -apple-system, Roboto, "Noto Sans CJK SC", sans-serif;
                -webkit-text-size-adjust: 100%;
              }
              .conv-stream {
                width: 100%;
                padding-bottom: 36px;
              }
              .thread-head {
                padding: 8px 16px 12px 16px;
                border-bottom: 1px solid $divider;
              }
              .thread-subject {
                font-size: 18px;
                font-weight: 700;
                line-height: 1.32;
                color: $textPrimary;
                word-wrap: break-word;
                margin: 0;
              }
              .thread-meta {
                display: flex;
                flex-wrap: wrap;
                align-items: center;
                gap: 6px;
                margin-top: 7px;
              }
              .pill {
                display: inline-block;
                font-size: 11px;
                font-weight: 600;
                padding: 2px 8px;
                border-radius: 6px;
                background: $chipBg;
                color: $textSecondary;
              }
              .pill-sent {
                background: $sentPillBg;
                color: $sentPillFg;
              }
              details.msg-row {
                background: $surfaceBg;
                border-bottom: 1px solid $divider;
              }
              summary.msg-summary {
                list-style: none;
                display: flex;
                align-items: flex-start;
                gap: 11px;
                padding: 11px 16px;
                cursor: pointer;
                -webkit-tap-highlight-color: transparent;
              }
              summary.msg-summary::-webkit-details-marker { display: none; }
              .avatar {
                width: 34px;
                height: 34px;
                min-width: 34px;
                border-radius: 50%;
                display: flex;
                align-items: center;
                justify-content: center;
                font-size: 14px;
                font-weight: 700;
                margin-top: 1px;
              }
              .sum-main {
                flex: 1;
                min-width: 0;
              }
              .sum-top {
                display: flex;
                align-items: center;
                justify-content: space-between;
                gap: 8px;
              }
              .sender-wrap {
                display: flex;
                align-items: center;
                gap: 6px;
                min-width: 0;
                flex: 1;
              }
              .sender {
                font-size: 14.5px;
                font-weight: 600;
                color: $textPrimary;
                overflow: hidden;
                text-overflow: ellipsis;
                white-space: nowrap;
              }
              .mini-tag {
                flex-shrink: 0;
                font-size: 10px;
                font-weight: 600;
                padding: 1px 6px;
                border-radius: 4px;
                background: $chipBg;
                color: $textSecondary;
              }
              .mini-tag-sent {
                background: $sentPillBg;
                color: $sentPillFg;
              }
              .time {
                font-size: 11.5px;
                color: $textMuted;
                white-space: nowrap;
                flex-shrink: 0;
              }
              .snippet {
                font-size: 13px;
                color: $textSecondary;
                margin-top: 2px;
                overflow: hidden;
                text-overflow: ellipsis;
                white-space: nowrap;
              }
              details.msg-row[open] .snippet { display: none; }
              details.msg-row[open] > summary.msg-summary { padding-bottom: 0; }
              .msg-content {
                padding-bottom: 10px;
              }
              .meta-wrap {
                margin: -14px 16px 10px 61px;
                padding: 0;
                position: relative;
              }
              details.meta-fold > summary {
                list-style: none;
                font-size: 12px;
                color: $textMuted;
                cursor: pointer;
                display: inline-block;
                max-width: 100%;
                overflow: hidden;
                text-overflow: ellipsis;
                white-space: nowrap;
                padding: 1px 0;
              }
              details.meta-fold > summary::-webkit-details-marker { display: none; }
              .meta-caret {
                color: $accent;
                margin-left: 3px;
              }
              .meta-table {
                margin-top: 6px;
                padding: 8px 10px;
                border-radius: 8px;
                background: $subtleBg;
                font-size: 12px;
                line-height: 1.5;
                color: $textSecondary;
                word-break: break-word;
              }
              .att-strip {
                display: flex;
                flex-wrap: wrap;
                gap: 6px;
                padding: 2px 16px 8px 16px;
              }
              .att-chip {
                display: inline-block;
                text-decoration: none;
                font-size: 12px;
                font-weight: 500;
                color: $textPrimary;
                background: $subtleBg;
                border: 1px solid $divider;
                border-radius: 8px;
                padding: 5px 10px;
                max-width: 100%;
                overflow: hidden;
                text-overflow: ellipsis;
                white-space: nowrap;
              }
              .html-surface {
                background: $htmlSurfaceBg;
                color: $htmlSurfaceFg;
                $htmlBandStyle
                font-size: 14px;
                line-height: 1.55;
                max-width: 100%;
                overflow-x: auto;
                word-wrap: break-word;
                overflow-wrap: break-word;
              }
              .html-surface img { max-width: 100% !important; height: auto !important; }
              .html-surface table { max-width: 100% !important; }
              .html-surface pre, .html-surface code { white-space: pre-wrap !important; word-break: break-word !important; }
              .html-surface a { color: $accent; word-break: break-word; }
              .html-surface.dark-body hr { border: none; border-top: 1px solid #2C3340; }
              .html-surface.dark-body table,
              .html-surface.dark-body td,
              .html-surface.dark-body th { border-color: #2C3340 !important; }
              .plain-surface {
                padding: 4px 16px 10px 16px;
                color: $textPrimary;
                font-size: 14px;
                line-height: 1.6;
                white-space: pre-wrap;
                word-wrap: break-word;
                overflow-wrap: break-word;
              }
              .plain-surface a { color: $accent; word-break: break-word; }
              .loading-note {
                font-size: 12px;
                color: $textMuted;
                margin-top: 6px;
                font-style: italic;
              }
              details.quote-fold {
                margin-top: 10px;
              }
              details.quote-fold > summary.dots-btn {
                list-style: none;
                display: inline-block;
                font-size: 12px;
                font-weight: 700;
                letter-spacing: 1.5px;
                line-height: 1;
                color: $textSecondary;
                background: $chipBg;
                border-radius: 10px;
                padding: 5px 11px;
                cursor: pointer;
              }
              details.quote-fold > summary.dots-btn::-webkit-details-marker { display: none; }
              .quote-body {
                margin-top: 8px;
                padding-left: 10px;
                border-left: 2px solid $divider;
                opacity: 0.85;
              }
              .msg-foot {
                display: flex;
                justify-content: flex-end;
                padding: 2px 16px 2px 16px;
              }
              .foot-link {
                font-size: 11.5px;
                color: $textMuted;
                text-decoration: none;
              }
              /* Long-thread middle collapsed stack (Outlook / Gmail style) */
              details.mid-stack {
                border-bottom: 1px solid $divider;
                background: $stackBg;
              }
              summary.mid-stack-bar {
                list-style: none;
                position: relative;
                display: flex;
                align-items: center;
                gap: 11px;
                padding: 10px 16px;
                cursor: pointer;
                -webkit-tap-highlight-color: transparent;
                border-top: 1px solid $divider;
                margin-top: -1px;
                box-shadow: inset 0 3px 0 $surfaceBg, inset 0 4px 0 $divider;
              }
              summary.mid-stack-bar::-webkit-details-marker { display: none; }
              .stack-count {
                width: 34px;
                height: 26px;
                min-width: 34px;
                border-radius: 13px;
                border: 1px solid $divider;
                background: $surfaceBg;
                color: $accent;
                font-size: 12px;
                font-weight: 700;
                display: flex;
                align-items: center;
                justify-content: center;
              }
              .stack-text {
                flex: 1;
                min-width: 0;
              }
              .stack-title {
                font-size: 13px;
                font-weight: 600;
                color: $textPrimary;
              }
              .stack-sub {
                font-size: 12px;
                color: $textMuted;
                margin-top: 1px;
                overflow: hidden;
                text-overflow: ellipsis;
                white-space: nowrap;
              }
              .stack-cue {
                font-size: 11.5px;
                color: $accent;
                flex-shrink: 0;
              }
              details.mid-stack[open] > summary.mid-stack-bar {
                box-shadow: none;
                padding: 8px 16px;
                border-bottom: 1px solid $divider;
              }
              details.mid-stack[open] .stack-closed-label { display: none; }
              details.mid-stack:not([open]) .stack-open-label { display: none; }
              details.mid-stack[open] .stack-sub { display: none; }
              .stack-items details.msg-row:last-child {
                border-bottom: none;
              }
            </style>
            </head>
            <body>
            <div class="conv-stream">
            """.trimIndent(),
        )

        // Subject header (shown once, clean flat Outlook style)
        sb.append("<div class=\"thread-head\">")
        sb.append("<h1 class=\"thread-subject\">")
        if (highImp) sb.append("❗ ")
        if (flagged) sb.append("★ ")
        sb.append(escapeHtml(subject))
        sb.append("</h1>")
        sb.append("<div class=\"thread-meta\">")
        if (isMulti) {
            sb.append("<span class=\"pill\">共 ${msgs.size} 封</span>")
        }
        val folders = msgs.map { shortFolderTag(it, input.sentFolderId) }
            .filter { it.isNotBlank() }
            .distinct()
        for (folder in folders.take(3)) {
            val pillCls = if (folder == "已发送") "pill pill-sent" else "pill"
            sb.append("<span class=\"$pillCls\">").append(escapeHtml(folder)).append("</span>")
        }
        sb.append("</div></div>")

        // Render segments (individual messages + collapsed middle stacks)
        for (seg in segments) {
            when (seg) {
                is ThreadRenderSegment.Single -> {
                    appendMessageRow(sb, input, seg.index, seg.expanded, isMulti, adaptDarkBody, avatarPalette)
                }
                is ThreadRenderSegment.CollapsedStack -> {
                    val stackMsgs = seg.indices.map { msgs[it] }
                    val senders = stackMsgs.map { it.fromName.trim() }.filter { it.isNotEmpty() }.distinct()
                    val senderLine = when {
                        senders.isEmpty() -> ""
                        senders.size <= 3 -> senders.joinToString(", ")
                        else -> "${senders.take(3).joinToString(", ")} 等 ${senders.size} 人"
                    }
                    val attCount = stackMsgs.count { it.hasAttachments }
                    val subLine = buildString {
                        append(senderLine)
                        if (attCount > 0) {
                            if (isNotEmpty()) append(" · ")
                            append("含 $attCount 封附件")
                        }
                    }
                    sb.append("<details class=\"mid-stack\">")
                    sb.append("<summary class=\"mid-stack-bar\">")
                    sb.append("<div class=\"stack-count\">").append(seg.indices.size).append("</div>")
                    sb.append("<div class=\"stack-text\">")
                    sb.append("<div class=\"stack-title\">")
                    sb.append("<span class=\"stack-closed-label\">其余 ${seg.indices.size} 封历史邮件</span>")
                    sb.append("<span class=\"stack-open-label\">收起这 ${seg.indices.size} 封历史邮件</span>")
                    sb.append("</div>")
                    if (subLine.isNotEmpty()) {
                        sb.append("<div class=\"stack-sub\">").append(escapeHtml(subLine)).append("</div>")
                    }
                    sb.append("</div>")
                    sb.append("<span class=\"stack-cue stack-closed-label\">展开 ▾</span>")
                    sb.append("<span class=\"stack-cue stack-open-label\">收起 ▴</span>")
                    sb.append("</summary>")
                    sb.append("<div class=\"stack-items\">")
                    for (idx in seg.indices) {
                        appendMessageRow(sb, input, idx, expanded = false, isMulti = isMulti, adaptDarkBody = adaptDarkBody, avatarPalette = avatarPalette)
                    }
                    sb.append("</div></details>")
                }
            }
        }

        sb.append("</div></body></html>")
        return sb.toString()
    }

    private fun appendMessageRow(
        sb: StringBuilder,
        input: ConversationRenderInput,
        idx: Int,
        expanded: Boolean,
        isMulti: Boolean,
        adaptDarkBody: Boolean,
        avatarPalette: List<Pair<String, String>>,
    ) {
        val msg = input.messages[idx]
        val isTarget = msg.id == input.targetMessageId
        val (avBg, avFg) = avatarPalette[abs(msg.fromName.hashCode()) % avatarPalette.size]
        val initial = escapeHtml(msg.fromName.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?")
        val shortTime = formatShortTime(msg.receivedMillis, input.today, input.zone)
        val fullTime = formatFullTime(msg.receivedMillis, input.zone)
        val attIcon = if (msg.hasAttachments) " 📎" else ""
        val isSent = isSentMessage(msg, input.sentFolderId)
        val folderTag = shortFolderTag(msg, input.sentFolderId)

        sb.append("<details class=\"msg-row\"")
        if (isTarget) sb.append(" id=\"msg-target\"")
        if (expanded) sb.append(" open")
        sb.append(">")

        // Header summary (tapping expands/collapses)
        sb.append("<summary class=\"msg-summary\">")
        sb.append("<div class=\"avatar\" style=\"background:$avBg;color:$avFg;\">").append(initial).append("</div>")
        sb.append("<div class=\"sum-main\">")
        sb.append("<div class=\"sum-top\">")
        sb.append("<div class=\"sender-wrap\">")
        sb.append("<span class=\"sender\">").append(escapeHtml(msg.fromName)).append(attIcon).append("</span>")
        if (isSent) {
            sb.append("<span class=\"mini-tag mini-tag-sent\">已发送</span>")
        } else if (isMulti && folderTag.isNotEmpty() && folderTag != shortFolderTag(input.messages.last(), input.sentFolderId)) {
            sb.append("<span class=\"mini-tag\">").append(escapeHtml(folderTag)).append("</span>")
        }
        sb.append("</div>")
        sb.append("<span class=\"time\">").append(escapeHtml(shortTime)).append("</span>")
        sb.append("</div>")
        val snippet = msg.bodyPreview.ifBlank { "(点击展开查看)" }
        sb.append("<div class=\"snippet\">").append(escapeHtml(snippet)).append("</div>")
        sb.append("</div>")
        sb.append("</summary>")

        // Expanded content
        sb.append("<div class=\"msg-content\">")

        val toSummary = briefToLine(msg).ifBlank { fullTime }
        sb.append("<div class=\"meta-wrap\"><details class=\"meta-fold\"><summary>")
            .append(escapeHtml(toSummary))
            .append("<span class=\"meta-caret\">▾</span></summary><div class=\"meta-table\">")
        sb.append("<div><b>时间:</b> ").append(escapeHtml(fullTime)).append("</div>")
        if (msg.folderPath.isNotBlank()) {
            sb.append("<div><b>文件夹:</b> ").append(escapeHtml(msg.folderPath)).append("</div>")
        }
        val fromDetail = if (msg.fromAddress.isNotBlank()) "${msg.fromName} <${msg.fromAddress}>" else msg.fromName
        sb.append("<div><b>发件人:</b> ").append(escapeHtml(fromDetail)).append("</div>")
        if (msg.toRecipients.isNotBlank()) {
            sb.append("<div><b>收件人:</b> ").append(escapeHtml(msg.toRecipients)).append("</div>")
        }
        if (msg.ccRecipients.isNotBlank()) {
            sb.append("<div><b>抄送:</b> ").append(escapeHtml(msg.ccRecipients)).append("</div>")
        }
        sb.append("</div></details></div>")

        val visibleAtts = input.attachmentsById[msg.id].orEmpty().filter { !it.isInline }
        if (visibleAtts.isNotEmpty()) {
            sb.append("<div class=\"att-strip\">")
            for ((attIdx, att) in visibleAtts.withIndex()) {
                val label = "📎 ${att.name} (${MailPolicy.formatFileSize(att.size)})"
                sb.append("<a class=\"att-chip\" href=\"outlook-att://$idx/$attIdx\">")
                    .append(escapeHtml(label))
                    .append("</a>")
            }
            sb.append("</div>")
        }

        val body = input.bodiesById[msg.id]
        if (body != null) {
            renderBodySection(
                sb = sb,
                body = body,
                cidMap = input.cidMapsById[msg.id].orEmpty(),
                idx = idx,
                isReplyInThread = isMulti && idx > 0,
                adaptDarkBody = adaptDarkBody,
            )
        } else {
            sb.append("<div class=\"plain-surface\">")
            sb.append(escapeHtml(msg.bodyPreview.ifBlank { "(暂无预览)" }))
            sb.append("<div class=\"loading-note\">正在后台加载完整正文…</div>")
            sb.append("</div>")
        }

        if (msg.webLink.isNotBlank()) {
            sb.append("<div class=\"msg-foot\"><a class=\"foot-link\" href=\"outlook-web://$idx\">在网页版 Outlook 打开 ↗</a></div>")
        }

        sb.append("</div></details>")
    }

    private fun renderBodySection(
        sb: StringBuilder,
        body: MailBody,
        cidMap: Map<String, String>,
        idx: Int,
        isReplyInThread: Boolean,
        adaptDarkBody: Boolean,
    ) {
        val surfaceCls = if (adaptDarkBody) "html-surface dark-body" else "html-surface"
        if (body.contentType.equals("html", ignoreCase = true)) {
            val scopeClass = "msg-scope-$idx"
            val fullWithCid = MailPolicy.replaceCidImages(body.content, cidMap)
            val fullSanitized = sanitizeEmailHtml(fullWithCid, scopeClass, adaptDark = adaptDarkBody)

            val (mainHtml, quotedHtml) = if (isReplyInThread) {
                resolveHtmlReplyParts(fullSanitized, body, cidMap, scopeClass, adaptDarkBody)
            } else {
                fullSanitized to ""
            }

            sb.append("<div class=\"$surfaceCls $scopeClass\">")
            sb.append(mainHtml)
            if (quotedHtml.isNotEmpty()) {
                sb.append("<details class=\"quote-fold\"><summary class=\"dots-btn\">•••</summary>")
                sb.append("<div class=\"quote-body\">").append(quotedHtml).append("</div>")
                sb.append("</details>")
            }
            sb.append("</div>")
        } else if (isReplyInThread && body.uniqueContent.isNotBlank() && body.uniqueContentType.equals("html", ignoreCase = true)) {
            val scopeClass = "msg-scope-$idx"
            val uniqueWithCid = MailPolicy.replaceCidImages(body.uniqueContent, cidMap)
            val uniqueSanitized = sanitizeEmailHtml(uniqueWithCid, scopeClass, adaptDark = adaptDarkBody)
            val (uMain, uQuoted) = splitQuotedHtml(uniqueSanitized)
            val (_, textQuoted) = splitQuotedText(body.content)
            val fullTextLen = body.content.trim().length
            val uniquePlainLen = plainTextLength(uMain)
            sb.append("<div class=\"$surfaceCls $scopeClass\">")
            sb.append(uMain)
            val fallbackQuote = when {
                uQuoted.isNotEmpty() -> uQuoted
                textQuoted.isNotEmpty() -> "<div style=\"white-space:pre-wrap\">${linkifyPlainText(textQuoted)}</div>"
                fullTextLen > uniquePlainLen + 20 -> "<div style=\"white-space:pre-wrap\">${linkifyPlainText(body.content)}</div>"
                else -> ""
            }
            if (fallbackQuote.isNotEmpty()) {
                sb.append("<details class=\"quote-fold\"><summary class=\"dots-btn\">•••</summary>")
                sb.append("<div class=\"quote-body\">").append(fallbackQuote).append("</div>")
                sb.append("</details>")
            }
            sb.append("</div>")
        } else {
            val (mainText, quotedText) = if (isReplyInThread) {
                resolveTextReplyParts(body)
            } else {
                body.content to ""
            }
            sb.append("<div class=\"plain-surface\">")
            sb.append(linkifyPlainText(mainText.ifBlank { "(空正文)" }))
            if (quotedText.isNotEmpty()) {
                sb.append("<details class=\"quote-fold\"><summary class=\"dots-btn\">•••</summary>")
                sb.append("<div class=\"quote-body\">").append(linkifyPlainText(quotedText)).append("</div>")
                sb.append("</details>")
            }
            sb.append("</div>")
        }
    }

    private fun resolveHtmlReplyParts(
        fullSanitized: String,
        body: MailBody,
        cidMap: Map<String, String>,
        scopeClass: String,
        adaptDarkBody: Boolean,
    ): Pair<String, String> {
        val (fullMain, fullQuoted) = splitQuotedHtml(fullSanitized)
        if (body.uniqueContent.isNotBlank() && body.uniqueContentType.equals("html", ignoreCase = true)) {
            val uniqueWithCid = MailPolicy.replaceCidImages(body.uniqueContent, cidMap)
            val uniqueSanitized = sanitizeEmailHtml(uniqueWithCid, scopeClass, adaptDark = adaptDarkBody)
            // Exchange uniqueBody may still retain x_mail-editor-reference-message-container; split it too
            val (uniqueMain, uniqueQuoted) = splitQuotedHtml(uniqueSanitized)
            val uniqueLen = plainTextLength(uniqueMain)
            val fullMainLen = plainTextLength(fullMain)
            val fullTotalLen = plainTextLength(fullSanitized)
            val uniqueHasMeaning = uniqueLen >= 2 || uniqueMain.contains("<img", ignoreCase = true)
            if (uniqueHasMeaning && uniqueLen < fullMainLen && fullTotalLen > uniqueLen + 20) {
                val folded = fullQuoted.ifBlank { uniqueQuoted }.ifBlank { fullSanitized }
                return uniqueMain to folded
            }
            if (uniqueHasMeaning && fullQuoted.isEmpty() && (uniqueQuoted.isNotEmpty() || fullTotalLen > uniqueLen + 20)) {
                return uniqueMain to uniqueQuoted.ifBlank { fullSanitized }
            }
        }
        return fullMain to fullQuoted
    }

    private fun resolveTextReplyParts(body: MailBody): Pair<String, String> {
        val (fullMain, fullQuoted) = splitQuotedText(body.content)
        if (body.uniqueContent.isNotBlank() && !body.uniqueContentType.equals("html", ignoreCase = true)) {
            val (uMain, uQuoted) = splitQuotedText(body.uniqueContent.trim())
            val fullTrim = body.content.trim()
            if (uMain.length >= 2 && fullTrim.length > uMain.length + 20) {
                return uMain to fullQuoted.ifBlank { uQuoted }.ifBlank { body.content }
            }
        }
        return fullMain to fullQuoted
    }

    private fun isSentMessage(msg: CachedMailMessage, sentFolderId: String): Boolean =
        (sentFolderId.isNotEmpty() && msg.folderId == sentFolderId) ||
            msg.folderPath == "已发送" ||
            msg.folderPath.equals("Sent Items", ignoreCase = true)

    private fun shortFolderTag(msg: CachedMailMessage, sentFolderId: String): String {
        if (isSentMessage(msg, sentFolderId)) return "已发送"
        return msg.folderPath.substringAfterLast(" / ").ifBlank { msg.folderPath }
    }

    private fun plainTextLength(html: String): Int = html
        .replace(STYLE_BLOCK, "")
        .replace(HTML_TAG_STRIP, " ")
        .replace("&nbsp;", " ", ignoreCase = true)
        .replace(Regex("\\s+"), " ")
        .trim()
        .length

    private fun briefToLine(msg: CachedMailMessage): String {
        if (msg.toRecipients.isBlank()) return msg.fromAddress
        val firstNames = msg.toRecipients.split(",").take(3).joinToString(", ") { part ->
            part.substringBefore('<').trim().ifEmpty { part.trim() }
        }
        return "发给 $firstNames"
    }

    private fun linkifyPlainText(text: String): String {
        val escaped = escapeHtml(text)
        return Regex("""(https?://[^\s<>"]+)""").replace(escaped) { m ->
            val url = m.groupValues[1]
            "<a href=\"$url\">$url</a>"
        }
    }

    private fun escapeHtml(s: String): String {
        if (s.isEmpty()) return ""
        val out = StringBuilder(s.length + 16)
        for (ch in s) {
            when (ch) {
                '&' -> out.append("&amp;")
                '<' -> out.append("&lt;")
                '>' -> out.append("&gt;")
                '"' -> out.append("&quot;")
                '\'' -> out.append("&#39;")
                else -> out.append(ch)
            }
        }
        return out.toString()
    }

    private fun formatShortTime(millis: Long, today: LocalDate, zone: ZoneId): String {
        if (millis <= 0L) return ""
        val zdt = Instant.ofEpochMilli(millis).atZone(zone)
        val date = zdt.toLocalDate()
        return when {
            date == today -> zdt.format(DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT))
            date == today.minusDays(1) -> "昨天 " + zdt.format(DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT))
            date.year == today.year -> zdt.format(DateTimeFormatter.ofPattern("M/d HH:mm", Locale.ROOT))
            else -> zdt.format(DateTimeFormatter.ofPattern("yyyy/M/d", Locale.ROOT))
        }
    }

    private fun formatFullTime(millis: Long, zone: ZoneId): String {
        if (millis <= 0L) return ""
        return Instant.ofEpochMilli(millis)
            .atZone(zone)
            .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT))
    }
}
