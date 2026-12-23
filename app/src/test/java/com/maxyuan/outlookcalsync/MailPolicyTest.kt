package com.maxyuan.outlookcalsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MailPolicyTest {
    private val fAlerts = CachedMailFolder("f1", "Alerts", "Inbox / Alerts")
    private val fTeam = CachedMailFolder("f2", "Team", "Team")

    private fun fetched(
        id: String,
        folderId: String = "f1",
        folderPath: String = "Inbox / Alerts",
        subject: String = "Sub $id",
        from: String = "Alice",
        receivedMillis: Long = 1000L,
        isReadRemote: Boolean = false,
        changeKey: String = "ck1",
        body: MailBody? = null,
    ) = FetchedMailMessage(
        id = id,
        folderId = folderId,
        folderPath = folderPath,
        conversationId = "c_$id",
        subject = subject,
        bodyPreview = "Preview $id",
        receivedMillis = receivedMillis,
        lastModified = "",
        changeKey = changeKey,
        isReadRemote = isReadRemote,
        importance = "normal",
        hasAttachments = false,
        fromName = from,
        fromAddress = "$from@example.invalid",
        toRecipients = "",
        ccRecipients = "",
        webLink = "",
        isFlagged = false,
        body = body,
    )

    @Test fun inboxModesRespectSearchFolderAndLocalReadState() {
        val oldest = MailPolicy.toCached(fetched("a", subject = "Notes"), true)
        val latest = oldest.copy(id = "b", receivedMillis = 2000L, subject = "Reply")
        val other = oldest.copy(id = "c", folderId = "f2", receivedMillis = 3000L)
        val pool = listOf(oldest, latest, other)
        val state = MailPolicy.markRead(MailReadState.EMPTY, listOf("a"))

        val thread = MailPresentation.rows(pool, state, "f1", true, "NOTES", true).single()
        assertEquals(listOf("a", "b"), thread.messages.map { it.id })
        assertEquals(1, thread.unreadCount)
        assertEquals("b", thread.latest.id)
        assertTrue(MailPresentation.rows(pool, state, "f1", true, "NOTES", false).isEmpty())
        val singles = MailPresentation.rows(pool, state, null, false, "", false)
        assertEquals(listOf("c", "b", "a"), singles.map { it.messages.single().id })
        assertEquals(listOf(false, false, true), singles.map { it.isRead })
    }

    @Test fun firstSyncSeedsFolderSilentlyWithoutSpuriousNotifications() {
        val outcome = MailPolicy.mergeSyncResult(
            previousSnapshot = MailSnapshot.EMPTY,
            previousReadState = MailReadState.EMPTY,
            selectedFolders = listOf(fAlerts),
            succeededFolderIds = setOf("f1"),
            fetchedByFolder = mapOf("f1" to listOf(fetched("m1", receivedMillis = 2000L), fetched("m2", receivedMillis = 1000L))),
            availableBodyIds = setOf("m1", "m2"),
            nowMillis = 5000L,
        )

        assertTrue(outcome.newlyArrivedUnread.isEmpty())
        assertEquals(setOf("f1"), outcome.readState.initializedFolderIds)
        assertEquals(setOf("m1", "m2"), outcome.readState.notifiedMessageIds)
        assertEquals(2, MailPolicy.unreadCount(outcome.snapshot.messages, outcome.readState))
    }

    @Test fun subsequentSyncNotifiesOnlyNewlyArrivedUnreadMessages() {
        val initial = MailPolicy.mergeSyncResult(
            previousSnapshot = MailSnapshot.EMPTY,
            previousReadState = MailReadState.EMPTY,
            selectedFolders = listOf(fAlerts),
            succeededFolderIds = setOf("f1"),
            fetchedByFolder = mapOf("f1" to listOf(fetched("m1", receivedMillis = 1000L))),
            availableBodyIds = setOf("m1"),
            nowMillis = 2000L,
        )

        val next = MailPolicy.mergeSyncResult(
            previousSnapshot = initial.snapshot,
            previousReadState = initial.readState,
            selectedFolders = listOf(fAlerts),
            succeededFolderIds = setOf("f1"),
            fetchedByFolder = mapOf(
                "f1" to listOf(
                    fetched("m3", receivedMillis = 3000L, isReadRemote = false),
                    fetched("m2", receivedMillis = 2500L, isReadRemote = true),
                    fetched("m1", receivedMillis = 1000L, isReadRemote = false),
                ),
            ),
            availableBodyIds = setOf("m1", "m2", "m3"),
            nowMillis = 4000L,
        )

        assertEquals(listOf("m3"), next.newlyArrivedUnread.map { it.id })
        assertEquals(listOf("m3", "m2", "m1"), next.snapshot.messages.map { it.id })
    }

    @Test fun partialFolderFailurePreservesPreviousCacheAndDropsUnselectedFolders() {
        val prev = MailSnapshot(
            updatedAtMillis = 1000L,
            folders = listOf(fAlerts, fTeam, CachedMailFolder("f3", "Old", "Old")),
            messages = listOf(
                MailPolicy.toCached(fetched("m1", folderId = "f1"), hasCachedBody = true),
                MailPolicy.toCached(fetched("m2", folderId = "f2", folderPath = "Team"), hasCachedBody = true),
                MailPolicy.toCached(fetched("m3", folderId = "f3", folderPath = "Old"), hasCachedBody = true),
            ),
        )
        val prevRead = MailReadState(localReadIds = setOf("m1", "m2", "m3"), initializedFolderIds = setOf("f1", "f2", "f3"))

        val outcome = MailPolicy.mergeSyncResult(
            previousSnapshot = prev,
            previousReadState = prevRead,
            selectedFolders = listOf(fAlerts, fTeam),
            succeededFolderIds = setOf("f1"), // f2 failed temporarily; f3 unselected
            fetchedByFolder = mapOf("f1" to listOf(fetched("m1_new", folderId = "f1", receivedMillis = 5000L))),
            availableBodyIds = setOf("m1_new"),
            nowMillis = 6000L,
        )

        assertEquals(setOf("m1_new", "m2"), outcome.snapshot.messages.mapTo(HashSet()) { it.id })
        assertEquals(setOf("m2"), outcome.readState.localReadIds)
        assertEquals(setOf("f1", "f2"), outcome.readState.initializedFolderIds)
    }

    @Test fun localReadAndUnreadOverrideRemoteReadState() {
        val unreadRemote = MailPolicy.toCached(fetched("m1", isReadRemote = false), hasCachedBody = true)
        val readRemote = MailPolicy.toCached(fetched("m2", isReadRemote = true), hasCachedBody = true)

        assertFalse(MailPolicy.isEffectivelyRead(unreadRemote, MailReadState.EMPTY))
        assertTrue(MailPolicy.isEffectivelyRead(readRemote, MailReadState.EMPTY))

        val markedRead = MailPolicy.markRead(MailReadState.EMPTY, listOf("m1"))
        assertTrue(MailPolicy.isEffectivelyRead(unreadRemote, markedRead))

        val markedUnread = MailPolicy.markUnread(markedRead, listOf("m1", "m2"))
        assertFalse(MailPolicy.isEffectivelyRead(unreadRemote, markedUnread))
        assertFalse(MailPolicy.isEffectivelyRead(readRemote, markedUnread))
    }

    @Test fun filtersByFolderUnreadAndSearchQuery() {
        val msgs = listOf(
            MailPolicy.toCached(fetched("m1", folderId = "f1", subject = "Build Failed", from = "CI Bot", isReadRemote = false), true),
            MailPolicy.toCached(fetched("m2", folderId = "f1", subject = "Weekly Sync", from = "Alice", isReadRemote = true), true),
            MailPolicy.toCached(fetched("m3", folderId = "f2", folderPath = "Team", subject = "GPU Tapeout", from = "Bob", isReadRemote = false), true),
        )
        assertEquals(listOf("m1"), MailPolicy.filterMessages(msgs, MailReadState.EMPTY, "f1", unreadOnly = true, query = "").map { it.id })
        assertEquals(listOf("m3"), MailPolicy.filterMessages(msgs, MailReadState.EMPTY, null, unreadOnly = false, query = "tapeout").map { it.id })
        assertEquals(listOf("m2"), MailPolicy.filterMessages(msgs, MailReadState.EMPTY, null, unreadOnly = false, query = "alice").map { it.id })
    }

    @Test fun needsBodyFetchDetectsMissingOrChangedBody() {
        val prev = mapOf(
            "m1" to MailPolicy.toCached(fetched("m1", changeKey = "ck1"), hasCachedBody = true),
            "m2" to MailPolicy.toCached(fetched("m2", changeKey = "ck1"), hasCachedBody = false),
        )
        assertFalse(MailPolicy.needsBodyFetch(fetched("m1", changeKey = "ck1"), prev) { true })
        assertTrue(MailPolicy.needsBodyFetch(fetched("m1", changeKey = "ck2"), prev) { true })
        assertTrue(MailPolicy.needsBodyFetch(fetched("m1", changeKey = "ck1"), prev) { false })
        assertTrue(MailPolicy.needsBodyFetch(fetched("m2", changeKey = "ck1"), prev) { true })
        assertTrue(MailPolicy.needsBodyFetch(fetched("m3", changeKey = "ck1"), prev) { false })
        assertFalse(MailPolicy.needsBodyFetch(fetched("m3", body = MailBody("text", "hi")), prev) { false })
    }

    @Test fun detectsRemoteImagesReplacesCidsAndSanitizesFilenames() {
        assertTrue(MailPolicy.hasRemoteImages("""<p><img src="https://tracker.invalid/px.gif"></p>"""))
        assertFalse(MailPolicy.hasRemoteImages("""<p><img src="cid:img1@mail"></p>"""))

        val replaced = MailPolicy.replaceCidImages(
            """<img src="cid:image001.png@01DB"><img src='cid:missing'>""",
            mapOf("image001.png@01DB" to "data:image/png;base64,AAA"),
        )
        assertEquals("""<img src="data:image/png;base64,AAA"><img src='cid:missing'>""", replaced)

        assertEquals("report_2026.pdf", MailPolicy.sanitizeFilename("../../report_2026.pdf"))
        assertEquals("evil.exe", MailPolicy.sanitizeFilename("C:\\Windows\\evil.exe"))
        assertEquals("attachment", MailPolicy.sanitizeFilename("..."))
        assertEquals("512 B", MailPolicy.formatFileSize(512))
        assertEquals("2.0 KB", MailPolicy.formatFileSize(2048))
        assertEquals("1.5 MB", MailPolicy.formatFileSize(1572864))

        val wrapped = MailPolicy.wrapHtmlForMobile("<html><head><style>p{color:black}</style></head><body>Hi</body></html>", darkSurface = true)
        assertTrue(wrapped.indexOf("#14161A") > wrapped.indexOf("p{color:black}"))
        assertTrue(wrapped.indexOf("#14161A") < wrapped.indexOf("</head>"))
    }

    @Test fun shortFolderLabelDisambiguatesDuplicateLeafNames() {
        val fA = CachedMailFolder("1", "Alerts", "Inbox / Alerts")
        val fB = CachedMailFolder("2", "Alerts", "Archive / Alerts")
        val fC = CachedMailFolder("3", "Team", "Inbox / Team")
        val all = listOf(fA, fB, fC)
        assertEquals("Inbox / Alerts", MailPolicy.shortFolderLabel(fA, all))
        assertEquals("Archive / Alerts", MailPolicy.shortFolderLabel(fB, all))
        assertEquals("Team", MailPolicy.shortFolderLabel(fC, all))
    }

    @Test fun reordersSelectedFoldersAndPreservesOrderOnSyncMerge() {
        val fA = CachedMailFolder("f1", "To me", "Inbox / To me")
        val fB = CachedMailFolder("f2", "LSF", "Inbox / LSF")
        val fC = CachedMailFolder("f3", "AIProcessed", "Inbox / AIProcessed")
        val initial = listOf(fA, fB, fC)

        assertEquals(listOf("f3", "f1", "f2"), MailPolicy.reorderFolders(initial, "f3", 0).map { it.id })
        assertEquals(listOf("f2", "f1", "f3"), MailPolicy.moveFolderBy(initial, "f2", -1).map { it.id })
        assertEquals(listOf("f1", "f3", "f2"), MailPolicy.moveFolderBy(initial, "f2", +1).map { it.id })
        assertEquals(listOf("f2", "f3", "f1"), MailPolicy.reorderFolders(initial, "f1", 99).map { it.id })
        assertEquals(listOf("f1", "f2", "f3"), MailPolicy.moveFolderBy(initial, "missing", -1).map { it.id })

        val customOrder = listOf(fC, fB, fA)
        val outcome = MailPolicy.mergeSyncResult(
            previousSnapshot = MailSnapshot.EMPTY,
            previousReadState = MailReadState.EMPTY,
            selectedFolders = customOrder,
            succeededFolderIds = emptySet(),
            fetchedByFolder = emptyMap(),
            availableBodyIds = emptySet(),
            nowMillis = 1000L,
        )
        assertEquals(listOf("f3", "f2", "f1"), outcome.snapshot.folders.map { it.id })
    }

    @Test fun groupsMessagesByConversationSortsByLatestAndKeepsContext() {
        val m1 = MailPolicy.toCached(
            fetched("m1", subject = "Tapeout Plan", from = "Alice", receivedMillis = 1000L, isReadRemote = true)
                .copy(conversationId = "conv-1", hasAttachments = true),
            hasCachedBody = true,
        )
        val m2 = MailPolicy.toCached(
            fetched("m2", subject = "RE: Tapeout Plan", from = "Bob", receivedMillis = 3000L, isReadRemote = false)
                .copy(conversationId = "conv-1"),
            hasCachedBody = true,
        )
        val m3 = MailPolicy.toCached(
            fetched("m3", subject = "Standalone Alert", from = "CI", receivedMillis = 2000L, isReadRemote = true)
                .copy(conversationId = "conv-2"),
            hasCachedBody = true,
        )
        val noConv = MailPolicy.toCached(
            fetched("m4", subject = "No Conv", from = "Dave", receivedMillis = 500L, isReadRemote = false)
                .copy(conversationId = ""),
            hasCachedBody = true,
        )

        val allThreads = MailPolicy.groupIntoThreads(
            messages = listOf(m1, m2, m3, noConv),
            readState = MailReadState.EMPTY,
            folderId = null,
            unreadOnly = false,
            query = "",
        )
        assertEquals(listOf("conv-1", "conv-2", "m4"), allThreads.map { it.threadKey })

        val t1 = allThreads.first()
        assertEquals(listOf("m1", "m2"), t1.messages.map { it.id })
        assertEquals("m2", t1.latest.id)
        assertEquals(1, t1.unreadCount)
        assertTrue(t1.hasAttachments)
        assertEquals("Alice, Bob", MailPolicy.participantsLabel(t1))

        val unreadOnly = MailPolicy.groupIntoThreads(
            messages = listOf(m1, m2, m3, noConv),
            readState = MailReadState.EMPTY,
            folderId = null,
            unreadOnly = true,
            query = "",
        )
        assertEquals(listOf("conv-1", "m4"), unreadOnly.map { it.threadKey })
        // Retains earlier read message m1 inside conv-1 for full thread context
        assertEquals(listOf("m1", "m2"), unreadOnly.first().messages.map { it.id })

        // Searching for earlier sender "alice" still matches the thread
        val byEarlierSender = MailPolicy.groupIntoThreads(
            messages = listOf(m1, m2, m3, noConv),
            readState = MailReadState.EMPTY,
            folderId = null,
            unreadOnly = false,
            query = "alice",
        )
        assertEquals(listOf("conv-1"), byEarlierSender.map { it.threadKey })
    }

    @Test fun mergesCrossFolderThreadPreservingLocalFolderLabelsAndChronologicalOrder() {
        val local = MailPolicy.toCached(
            fetched("m1", folderId = "f_inbox", folderPath = "Inbox / Alerts", receivedMillis = 1000L)
                .copy(conversationId = "c1"),
            hasCachedBody = true,
        )
        val remoteSame = MailPolicy.toCached(
            fetched("m1", folderId = "f_inbox", folderPath = "其他文件夹", receivedMillis = 1000L)
                .copy(conversationId = "c1"),
            hasCachedBody = false,
        )
        val remoteSent = MailPolicy.toCached(
            fetched("m2", folderId = "f_sent", folderPath = "已发送", from = "Max", receivedMillis = 2000L)
                .copy(conversationId = "c1"),
            hasCachedBody = true,
        )
        val merged = MailPolicy.mergeThreadMessages(listOf(local), listOf(remoteSent, remoteSame))
        assertEquals(listOf("m1", "m2"), merged.map { it.id })
        assertEquals("Inbox / Alerts", merged[0].folderPath)
        assertTrue(merged[0].hasCachedBody)
        assertEquals("已发送", merged[1].folderPath)
    }
}
