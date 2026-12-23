package com.maxyuan.outlookcalsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

class MailConversationRendererTest {
    private fun msg(
        id: String,
        from: String,
        subject: String = "Tapeout Plan",
        receivedMillis: Long = 1700000000000L,
        hasAttachments: Boolean = false,
        folderId: String = "f1",
        folderPath: String = "Inbox / Alerts",
    ) = CachedMailMessage(
        id = id,
        folderId = folderId,
        folderPath = folderPath,
        conversationId = "conv-1",
        subject = subject,
        bodyPreview = "Preview from $from",
        receivedMillis = receivedMillis,
        lastModified = "",
        changeKey = "ck",
        isReadRemote = true,
        importance = "normal",
        hasAttachments = hasAttachments,
        fromName = from,
        fromAddress = "${from.lowercase()}@example.invalid",
        toRecipients = "Max <max@example.invalid>",
        ccRecipients = "",
        webLink = "https://outlook.office.com/mail/$id",
        isFlagged = false,
        hasCachedBody = true,
    )

    @Test fun readerEscapesFileAndSenderLabelsAndKeepsNonInlineIndices() {
        val mail = msg("m", "Alice Park", subject = "<Draft> & notes", hasAttachments = true)
        val attachment = MailAttachmentMeta("a", "a <b>&.pdf", "application/pdf", 2048, false, "")
        val html = MailConversationRenderer.renderConversationHtml(
            ConversationRenderInput(
                messages = listOf(mail),
                bodiesById = mapOf("m" to MailBody("html", "<p>Hello</p>")),
                attachmentsById = mapOf("m" to listOf(attachment.copy(isInline = true), attachment)),
                cidMapsById = emptyMap(),
                initiallyExpandedIds = setOf("m"),
                targetMessageId = "m",
                expandAllOverride = null,
                isNightTheme = true,
                darkHtmlBody = false,
            ),
        )
        assertTrue(html.contains("&lt;Draft&gt; &amp; notes"))
        assertTrue(html.contains(">AP</div>"))
        assertTrue(html.contains("a &lt;b&gt;&amp;.pdf"))
        assertTrue(html.contains(">PDF</span>"))
        assertTrue(html.contains("outlook-att://0/0"))
        assertFalse(html.contains("outlook-att://0/1"))
        assertFalse(html.contains("html-surface dark-body"))
    }

    @Test fun splitsModernOutlookMobileExchangeWordHtmlAndGmailQuotedReplies() {
        // Real Outlook Mobile / Exchange x_ prefixed container
        val mobileHtml = """
            <div>Looks fine to me.</div>
            <div><br></div>
            <div id="x_mail-editor-reference-message-container">
              <div><b>发件人:</b> Max Yuan<br><b>日期:</b> 2026年10月27日</div>
            </div>
        """.trimIndent()
        val (mMain, mQuoted) = MailConversationRenderer.splitQuotedHtml(mobileHtml)
        assertEquals("<div>Looks fine to me.</div>", mMain)
        assertTrue(mQuoted.contains("x_mail-editor-reference-message-container"))

        val outlookHtml = """
            <div>Sounds good, let's ship it!</div>
            <div id="appendonsend"></div>
            <hr>
            <div id="divRplyFwdMsg"><b>From:</b> Alice<br>Old message</div>
        """.trimIndent()
        val (main, quoted) = MailConversationRenderer.splitQuotedHtml(outlookHtml)
        assertEquals("<div>Sounds good, let's ship it!</div>", main)
        assertTrue(quoted.contains("divRplyFwdMsg"))

        val wordHtml = """
            <p class="MsoNormal">Agreed, proceeding today.</p>
            <div style="border:none;border-top:solid #E1E1E1 1.0pt;padding:3.0pt 0cm 0cm 0cm">
            <p class="MsoNormal"><b>From:</b> Alice</p></div>
        """.trimIndent()
        val (wMain, wQuoted) = MailConversationRenderer.splitQuotedHtml(wordHtml)
        assertEquals("""<p class="MsoNormal">Agreed, proceeding today.</p>""", wMain)
        assertTrue(wQuoted.contains("#E1E1E1"))

        val gmailHtml = """<p>Thanks!</p><div class="gmail_quote">On Tue Alice wrote...</div>"""
        val (gMain, gQuoted) = MailConversationRenderer.splitQuotedHtml(gmailHtml)
        assertEquals("<p>Thanks!</p>", gMain)
        assertTrue(gQuoted.contains("gmail_quote"))

        // Forwarded email with no intro text should NOT fold away the entire body
        val pureForward = """<div id="divRplyFwdMsg"><b>From:</b> Boss<br>Important notice</div>"""
        val (fMain, fQuoted) = MailConversationRenderer.splitQuotedHtml(pureForward)
        assertEquals(pureForward, fMain)
        assertEquals("", fQuoted)
    }

    @Test fun splitsPlainTextQuotedReplies() {
        val text = "Looks good to me.\n\n-----Original Message-----\nFrom: Alice\nSent: Monday\nOriginal body"
        val (main, quoted) = MailConversationRenderer.splitQuotedText(text)
        assertEquals("Looks good to me.", main)
        assertTrue(quoted.startsWith("-----Original Message-----"))
    }

    @Test fun sanitizesScriptsEventsCustomSchemesStripsStyleCommentsAndAdaptsDarkColors() {
        val dirty = """
            <html><head><style><!-- body { color: #000000; background-color: #ffffff; } .x { color: #16a34a; } --></style></head>
            <body>
              <p onclick="alert(1)" style="color:rgb(0,0,0); background-color:white;">Hello</p>
              <a href="https://example.invalid" style="color:#0563C1">Link</a>
              <span style="color:#22c55e">Green</span>
              <script>evil()</script>
              <a href="outlook-att://0/0">fake</a>
              <a href="javascript:steal()">js</a>
              <iframe src="https://evil.invalid"></iframe>
            </body></html>
        """.trimIndent()
        val cleanDark = MailConversationRenderer.sanitizeEmailHtml(dirty, "msg-scope-0", adaptDark = true)
        assertFalse(cleanDark.contains("<script", ignoreCase = true))
        assertFalse(cleanDark.contains("onclick", ignoreCase = true))
        assertFalse(cleanDark.contains("<iframe", ignoreCase = true))
        assertFalse(cleanDark.contains("outlook-att://"))
        assertFalse(cleanDark.contains("javascript:"))
        assertFalse(cleanDark.contains("<!--"))
        assertTrue(cleanDark.contains("@scope (.msg-scope-0)"))
        assertTrue(cleanDark.contains("color:#E5E7EB"))
        assertTrue(cleanDark.contains("background-color:transparent"))
        assertTrue(cleanDark.contains("color:#6CB4FF"))
        assertTrue(cleanDark.contains("color:#22c55e"))
    }

    @Test fun plansLongThreadMiddleStackAndUnstacksOnExpandAll() {
        val msgs = (1..6).map { i -> msg("m$i", "User$i", receivedMillis = i * 1000L) }
        val defaultSegs = MailConversationRenderer.planSegments(
            messages = msgs,
            initiallyExpandedIds = setOf("m6"),
            targetMessageId = "m6",
            expandAllOverride = null,
        )
        assertEquals(
            listOf(
                ThreadRenderSegment.Single(0, expanded = false),
                ThreadRenderSegment.CollapsedStack(listOf(1, 2, 3, 4)),
                ThreadRenderSegment.Single(5, expanded = true),
            ),
            defaultSegs,
        )

        val allOpen = MailConversationRenderer.planSegments(
            messages = msgs,
            initiallyExpandedIds = setOf("m6"),
            targetMessageId = "m6",
            expandAllOverride = true,
        )
        assertEquals(6, allOpen.size)
        assertTrue(allOpen.all { it is ThreadRenderSegment.Single && it.expanded })

        val three = msgs.take(3)
        val threeSegs = MailConversationRenderer.planSegments(
            messages = three,
            initiallyExpandedIds = setOf("m3"),
            targetMessageId = "m3",
            expandAllOverride = null,
        )
        assertEquals(
            listOf(
                ThreadRenderSegment.Single(0, expanded = false),
                ThreadRenderSegment.Single(1, expanded = false),
                ThreadRenderSegment.Single(2, expanded = true),
            ),
            threeSegs,
        )
    }

    @Test fun rendersFlatOutlookThreadWithMiddleStackSentBadgeDarkBodyAndNestedQuoteFold() {
        val m1 = msg("m1", "Alice", receivedMillis = 1700000000000L, hasAttachments = true)
        val m2 = msg("m2", "Max", receivedMillis = 1700001000000L, folderId = "f_sent", folderPath = "已发送")
        val m3 = msg("m3", "Charlie", receivedMillis = 1700002000000L, hasAttachments = true)
        val m4 = msg("m4", "Bob", subject = "RE: Tapeout Plan", receivedMillis = 1700003600000L)
        val html = MailConversationRenderer.renderConversationHtml(
            ConversationRenderInput(
                messages = listOf(m1, m2, m3, m4),
                bodiesById = mapOf(
                    "m1" to MailBody("text", "Initial proposal"),
                    "m2" to MailBody("text", "Sent reply\n\nFrom: Alice\nSent: Mon\nOld", "html", "<div>Sent reply</div>"),
                    "m3" to MailBody("text", "Follow up"),
                    // Even when uniqueBody still retains x_mail-editor-reference-message-container, quote must fold!
                    "m4" to MailBody(
                        contentType = "html",
                        content = "<div style=\"color:rgb(0,0,0)\">Approved cleanly!</div><div id=\"mail-editor-reference-message-container\"><b>发件人:</b> Max</div>",
                        uniqueContentType = "html",
                        uniqueContent = "<div style=\"color:rgb(0,0,0)\">Approved cleanly!</div><div id=\"x_mail-editor-reference-message-container\"><b>发件人:</b> Max</div>",
                    ),
                ),
                attachmentsById = mapOf(
                    "m1" to listOf(MailAttachmentMeta("a1", "plan.pdf", "application/pdf", 20480L, false, "")),
                ),
                cidMapsById = emptyMap(),
                initiallyExpandedIds = setOf("m4"),
                targetMessageId = "m4",
                expandAllOverride = null,
                isNightTheme = true,
                darkHtmlBody = true,
                sentFolderId = "f_sent",
                zone = ZoneOffset.UTC,
                today = LocalDate.of(2026, 12, 18),
            ),
        )

        assertTrue(html.contains("Tapeout Plan"))
        assertTrue(html.contains("共 4 封"))
        assertTrue(html.contains("""<details class="msg-row">"""))
        assertTrue(html.contains("""<details class="mid-stack">"""))
        assertTrue(html.contains("其余 2 封历史邮件"))
        assertTrue(html.contains("含 1 封附件"))
        assertTrue(html.contains("""<details class="msg-row" id="msg-target" open>"""))
        assertTrue(html.contains("mini-tag-sent\">已发送</span>"))
        assertTrue(html.contains("""href="outlook-att://0/0""""))
        assertTrue(html.contains("plan.pdf"))
        // Quote folded behind ••• and dark mode text adapted
        assertTrue(html.contains("""<summary class="dots-btn">•••</summary>"""))
        assertTrue(html.contains("Approved cleanly!"))
        assertTrue(html.contains("html-surface dark-body"))
        assertTrue(html.contains("color:#E5E7EB"))
        // Main reply appears BEFORE its ••• while quoted 发件人 appears AFTER •••
        val approvedIdx = html.indexOf("Approved cleanly!")
        val dotsIdx = html.indexOf("""<summary class="dots-btn">•••</summary>""", startIndex = approvedIdx)
        val quotedFromIdx = html.indexOf("<b>发件人:</b> Max", startIndex = approvedIdx)
        assertTrue(approvedIdx > 0)
        assertTrue(dotsIdx > approvedIdx)
        assertTrue(quotedFromIdx > dotsIdx)
    }
}
