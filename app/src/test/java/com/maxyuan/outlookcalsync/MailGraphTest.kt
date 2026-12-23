package com.maxyuan.outlookcalsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MailGraphTest {
    @Test fun listsFoldersRecursivelySkipsHiddenAndBuildsPaths() {
        val folders = listOutlookMailFolders { url ->
            when {
                url.startsWith("https://graph.microsoft.com/v1.0/me/mailFolders?") -> HttpResult(
                    200,
                    """
                    {"value":[
                      {"id":"f_inbox","displayName":"Inbox","parentFolderId":"root","childFolderCount":2,"unreadItemCount":3,"totalItemCount":40,"isHidden":false},
                      {"id":"f_hidden","displayName":"Yammer","parentFolderId":"root","childFolderCount":0,"unreadItemCount":0,"totalItemCount":5,"isHidden":true},
                      {"id":"f_alerts","displayName":"Alerts","parentFolderId":"root","childFolderCount":0,"unreadItemCount":1,"totalItemCount":12}
                    ]}
                    """.trimIndent(),
                    "",
                )
                url.contains("/mailFolders/f_inbox/childFolders?") -> HttpResult(
                    200,
                    """
                    {"value":[
                      {"id":"f_team","displayName":"Team","parentFolderId":"f_inbox","childFolderCount":1,"unreadItemCount":2,"totalItemCount":8},
                      {"id":"f_builds","displayName":"Builds","parentFolderId":"f_inbox","childFolderCount":0,"unreadItemCount":0,"totalItemCount":15}
                    ]}
                    """.trimIndent(),
                    "",
                )
                url.contains("/mailFolders/f_team/childFolders?") -> HttpResult(
                    200,
                    """
                    {"value":[
                      {"id":"f_urgent","displayName":"Urgent","parentFolderId":"f_team","childFolderCount":0,"unreadItemCount":1,"totalItemCount":2}
                    ]}
                    """.trimIndent(),
                    "",
                )
                else -> error("Unexpected url: $url")
            }
        }

        assertEquals(
            listOf("Alerts", "Inbox", "Inbox / Builds", "Inbox / Team", "Inbox / Team / Urgent"),
            folders.map { it.fullPath },
        )
        assertEquals(listOf(0, 0, 1, 1, 2), folders.map { it.depth })
        assertEquals(3, folders.first { it.id == "f_inbox" }.unreadItemCount)
    }

    @Test fun listsFolderMessagesWithPaginationAndRespectsMaxLimit() {
        val next = "https://graph.microsoft.com/v1.0/me/mailFolders/f1/messages?\$skip=2"
        val messages = listOutlookFolderMessages(
            folderId = "f1",
            folderPath = "Inbox / Alerts",
            maxMessages = 3,
            includeBody = true,
        ) { url ->
            if (url == next) {
                HttpResult(
                    200,
                    """
                    {"value":[
                      {"id":"m3","subject":"Third","bodyPreview":"p3","receivedDateTime":"2026-12-18T10:00:00Z","isRead":true,"from":{"emailAddress":{"name":"Bob","address":"bob@example.invalid"}},"body":{"contentType":"text","content":"plain body"}},
                      {"id":"m4","subject":"Fourth","bodyPreview":"p4","receivedDateTime":"2026-12-18T09:00:00Z","isRead":true}
                    ]}
                    """.trimIndent(),
                    "",
                )
            } else {
                assertTrue(url.contains("body"))
                HttpResult(
                    200,
                    """
                    {"value":[
                      {"id":"m1","subject":"First","bodyPreview":"hello\n  world","receivedDateTime":"2026-12-18T12:00:00Z","changeKey":"ck1","isRead":false,"importance":"high","hasAttachments":true,"flag":{"flagStatus":"flagged"},"from":{"emailAddress":{"name":"Alice","address":"alice@example.invalid"}},"toRecipients":[{"emailAddress":{"name":"Max","address":"max@example.invalid"}}],"webLink":"https://outlook.office.com/mail/id/m1","body":{"contentType":"html","content":"<p>Hi</p>"}},
                      {"id":"m2","subject":null,"bodyPreview":"","receivedDateTime":"2026-12-18T11:00:00Z","isRead":false,"from":{"emailAddress":{"name":"","address":"ci@example.invalid"}},"body":{"contentType":"text","content":"ok"}}
                    ],"@odata.nextLink":"$next"}
                    """.trimIndent(),
                    "",
                )
            }
        }

        assertEquals(listOf("m1", "m2", "m3"), messages.map { it.id })
        val m1 = messages[0]
        assertEquals("First", m1.subject)
        assertEquals("hello world", m1.bodyPreview)
        assertEquals("Alice", m1.fromName)
        assertEquals("Max <max@example.invalid>", m1.toRecipients)
        assertTrue(m1.isFlagged)
        assertTrue(m1.hasAttachments)
        assertEquals("high", m1.importance)
        assertNotNull(m1.body)
        assertEquals("html", m1.body!!.contentType)
        assertEquals("<p>Hi</p>", m1.body!!.content)

        val m2 = messages[1]
        assertEquals("(无主题)", m2.subject)
        assertEquals("ci@example.invalid", m2.fromName)
    }

    @Test fun omitsBodyWhenIncludeBodyIsFalse() {
        val messages = listOutlookFolderMessages(
            folderId = "f1",
            folderPath = "Alerts",
            maxMessages = 10,
            includeBody = false,
        ) { url ->
            assertFalse(url.contains(",body"))
            HttpResult(
                200,
                """{"value":[{"id":"m1","subject":"Sub","receivedDateTime":"2026-12-18T12:00:00Z","isRead":false}]}""",
                "",
            )
        }
        assertNull(messages.single().body)
    }

    @Test fun fetchesMessageBodyAndAttachments() {
        val body = fetchOutlookMessageBody("m+1/=") { url ->
            assertTrue(url.contains("m%2B1%2F%3D"))
            HttpResult(200, """{"id":"m+1/=","body":{"contentType":"HTML","content":"<b>hi</b>"}}""", "")
        }
        assertEquals("html", body.contentType)
        assertEquals("<b>hi</b>", body.content)

        val attachments = listOutlookMessageAttachments("m1") {
            HttpResult(
                200,
                """
                {"value":[
                  {"id":"a1","name":"report.pdf","contentType":"application/pdf","size":10240,"isInline":false,"contentId":null},
                  {"id":"a2","name":"img.png","contentType":"image/png","size":2048,"isInline":true,"contentId":"<cid123@outlook>"}
                ]}
                """.trimIndent(),
                "",
            )
        }
        assertEquals(2, attachments.size)
        assertEquals("report.pdf", attachments[0].name)
        assertFalse(attachments[0].isInline)
        assertTrue(attachments[1].isInline)
        assertEquals("cid123@outlook", attachments[1].contentId)
    }

    @Test fun fetchesCrossFolderConversationOmitsOrderbyDedupsAndParsesUniqueBody() {
        val fetched = listOutlookConversationMessages(
            conversationId = "AAQk'conv1",
            folderLabelsById = mapOf("f_inbox" to "Inbox / Alerts"),
            deletedItemsFolderId = "f_deleted",
            sentItemsFolderId = "f_sent",
            preferredFolderIds = setOf("f_inbox"),
            preserveMessageId = "m_inbox",
        ) { url ->
            // Must NOT send $orderby with $filter=conversationId eq ... (triggers Graph InefficientFilter)
            assertFalse(url.contains("orderby"))
            assertTrue(url.contains("AAQk%27%27conv1"))
            assertTrue(url.contains("uniqueBody"))
            HttpResult(
                200,
                """
                {"value":[
                  {"id":"m_draft","parentFolderId":"f_drafts","isDraft":true,"receivedDateTime":"2026-12-18T12:00:00Z","subject":"Draft"},
                  {"id":"m_del","parentFolderId":"f_deleted","isDraft":false,"receivedDateTime":"2026-12-18T11:30:00Z","subject":"Deleted"},
                  {"id":"m_sent_dup","parentFolderId":"f_sent","isDraft":false,"internetMessageId":"<dup@example>","sentDateTime":"2026-12-18T10:00:00Z","subject":"Thread","from":{"emailAddress":{"name":"Max","address":"max@example.invalid"}},"body":{"contentType":"html","content":"<p>dup</p>"}},
                  {"id":"m_inbox","parentFolderId":"f_inbox","isDraft":false,"internetMessageId":"<dup@example>","receivedDateTime":"2026-12-18T10:00:01Z","subject":"Thread","from":{"emailAddress":{"name":"Max","address":"max@example.invalid"}},"body":{"contentType":"html","content":"<p>dup</p>"}},
                  {"id":"m_sent_reply","parentFolderId":"f_sent","isDraft":false,"internetMessageId":"<reply@example>","sentDateTime":"2026-12-18T11:00:00Z","subject":"RE: Thread","from":{"emailAddress":{"name":"Max","address":"max@example.invalid"}},"body":{"contentType":"html","content":"<p>New reply</p><hr><div>Old quoted history text here...</div>"},"uniqueBody":{"contentType":"html","content":"<p>New reply</p>"}},
                  {"id":"m_other","parentFolderId":"f_archive","isDraft":false,"internetMessageId":"<orig@example>","receivedDateTime":"2026-12-18T09:00:00Z","subject":"Thread","from":{"emailAddress":{"name":"Alice","address":"alice@example.invalid"}},"body":{"contentType":"text","content":"Origin"}}
                ]}
                """.trimIndent(),
                "",
            )
        }

        // Draft and Deleted excluded; duplicate internetMessageId kept preferred Inbox copy; sorted oldest -> newest
        assertEquals(listOf("m_other", "m_inbox", "m_sent_reply"), fetched.map { it.id })
        assertEquals("其他文件夹", fetched[0].folderPath)
        assertEquals("Inbox / Alerts", fetched[1].folderPath)
        assertEquals("已发送", fetched[2].folderPath)
        assertTrue(fetched[2].receivedMillis > fetched[1].receivedMillis)
        assertEquals("<p>New reply</p>", fetched[2].body!!.uniqueContent)
        assertEquals("html", fetched[2].body!!.uniqueContentType)
    }

    @Test fun fetchesWellKnownFolderAndHandles404() {
        val sent = fetchWellKnownMailFolder("sentitems") { url ->
            assertTrue(url.contains("/me/mailFolders/sentitems?"))
            HttpResult(200, """{"id":"f_sent","displayName":"Sent Items"}""", "")
        }
        assertEquals("f_sent" to "Sent Items", sent)

        val missing = fetchWellKnownMailFolder("archive") { HttpResult(404, "{}", "") }
        assertNull(missing)
    }

    @Test fun reportsAuthErrorWithoutLeakingBody() {
        val ex = assertThrows(GraphException::class.java) {
            listOutlookMailFolders {
                HttpResult(403, """{"error":{"code":"ErrorAccessDenied","message":"secret"}}""", "req-99")
            }
        }
        assertTrue(ex.needsUser)
        assertEquals(403, ex.statusCode)
        assertEquals("列出邮件文件夹失败 (HTTP 403): ErrorAccessDenied | request-id=req-99", ex.message)
    }
}
