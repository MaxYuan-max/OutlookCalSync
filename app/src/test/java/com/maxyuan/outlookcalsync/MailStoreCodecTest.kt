package com.maxyuan.outlookcalsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MailStoreCodecTest {
    @Test fun roundTripsSnapshotReadStateBodyAttachmentsAndSelectedFolders() {
        val folders = listOf(
            CachedMailFolder("f1", "Alerts", "Inbox / Alerts"),
            CachedMailFolder("f2", "Team", "Team"),
        )
        val snap = MailSnapshot(
            updatedAtMillis = 1700000000000L,
            folders = folders,
            messages = listOf(
                CachedMailMessage(
                    id = "m1",
                    folderId = "f1",
                    folderPath = "Inbox / Alerts",
                    conversationId = "conv1",
                    subject = "Tapeout Ready",
                    bodyPreview = "All checks passed",
                    receivedMillis = 1700000000000L,
                    lastModified = "2026-12-18T10:00:00Z",
                    changeKey = "ck-1",
                    isReadRemote = false,
                    importance = "high",
                    hasAttachments = true,
                    fromName = "Alice",
                    fromAddress = "alice@example.invalid",
                    toRecipients = "Max <max@example.invalid>",
                    ccRecipients = "Bob <bob@example.invalid>",
                    webLink = "https://outlook.office.com/mail/id/m1",
                    isFlagged = true,
                    hasCachedBody = true,
                ),
            ),
        )
        assertEquals(snap, MailStoreCodec.decodeSnapshot(MailStoreCodec.encodeSnapshot(snap)))

        val readState = MailReadState(
            localReadIds = setOf("m1"),
            localUnreadIds = setOf("m2"),
            initializedFolderIds = setOf("f1"),
            notifiedMessageIds = setOf("m1", "m2"),
        )
        assertEquals(readState, MailStoreCodec.decodeReadState(MailStoreCodec.encodeReadState(readState)))

        val body = MailBody("html", "<p>Hello</p><hr><p>Old</p>", "html", "<p>Hello</p>")
        assertEquals(body, MailStoreCodec.decodeBody(MailStoreCodec.encodeBody(body)))
        // Backward compatibility with legacy body files lacking ut/uc
        assertEquals(MailBody("text", "legacy"), MailStoreCodec.decodeBody("""{"t":"text","c":"legacy"}"""))

        assertEquals(snap.messages, MailStoreCodec.decodeMessageList(MailStoreCodec.encodeMessageList(snap.messages)))
        val dirMap = mapOf("f1" to "Inbox / Alerts", "f_sent" to "Sent Items")
        assertEquals(dirMap, MailStoreCodec.decodeFolderDirectory(MailStoreCodec.encodeFolderDirectory(dirMap)))

        val atts = listOf(
            MailAttachmentMeta("a1", "spec.pdf", "application/pdf", 12345L, false, ""),
            MailAttachmentMeta("a2", "inline.png", "image/png", 512L, true, "cid1"),
        )
        assertEquals(atts, MailStoreCodec.decodeAttachments(MailStoreCodec.encodeAttachments(atts)))

        assertEquals(folders, MailStoreCodec.decodeSelectedFolders(MailStoreCodec.encodeSelectedFolders(folders)))
    }

    @Test fun handlesCorruptOrBlankJsonGracefully() {
        assertEquals(MailSnapshot.EMPTY, MailStoreCodec.decodeSnapshot("{not json"))
        assertEquals(MailReadState.EMPTY, MailStoreCodec.decodeReadState(""))
        assertNull(MailStoreCodec.decodeBody("broken"))
        assertNull(MailStoreCodec.decodeAttachments("broken"))
        assertEquals(emptyList<CachedMailFolder>(), MailStoreCodec.decodeSelectedFolders("broken"))
    }
}
