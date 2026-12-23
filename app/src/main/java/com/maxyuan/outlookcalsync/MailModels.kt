package com.maxyuan.outlookcalsync

internal data class MailFolder(
    val id: String,
    val displayName: String,
    val parentFolderId: String,
    val fullPath: String,
    val depth: Int,
    val childFolderCount: Int,
    val unreadItemCount: Int,
    val totalItemCount: Int,
)

internal data class MailBody(
    val contentType: String, // "html" or "text"
    val content: String,
    val uniqueContentType: String = "",
    val uniqueContent: String = "",
)

internal data class MailAttachmentMeta(
    val id: String,
    val name: String,
    val contentType: String,
    val size: Long,
    val isInline: Boolean,
    val contentId: String,
)

internal data class FetchedMailMessage(
    val id: String,
    val folderId: String,
    val folderPath: String,
    val conversationId: String,
    val subject: String,
    val bodyPreview: String,
    val receivedMillis: Long,
    val lastModified: String,
    val changeKey: String,
    val isReadRemote: Boolean,
    val importance: String,
    val hasAttachments: Boolean,
    val fromName: String,
    val fromAddress: String,
    val toRecipients: String,
    val ccRecipients: String,
    val webLink: String,
    val isFlagged: Boolean,
    val body: MailBody? = null,
)

internal data class CachedMailMessage(
    val id: String,
    val folderId: String,
    val folderPath: String,
    val conversationId: String,
    val subject: String,
    val bodyPreview: String,
    val receivedMillis: Long,
    val lastModified: String,
    val changeKey: String,
    val isReadRemote: Boolean,
    val importance: String,
    val hasAttachments: Boolean,
    val fromName: String,
    val fromAddress: String,
    val toRecipients: String,
    val ccRecipients: String,
    val webLink: String,
    val isFlagged: Boolean,
    val hasCachedBody: Boolean,
)

internal data class CachedMailFolder(
    val id: String,
    val displayName: String,
    val fullPath: String,
)

internal data class MailSnapshot(
    val updatedAtMillis: Long,
    val folders: List<CachedMailFolder>,
    val messages: List<CachedMailMessage>,
) {
    companion object {
        val EMPTY = MailSnapshot(0L, emptyList(), emptyList())
    }
}

internal data class MailReadState(
    val localReadIds: Set<String> = emptySet(),
    val localUnreadIds: Set<String> = emptySet(),
    val initializedFolderIds: Set<String> = emptySet(),
    val notifiedMessageIds: Set<String> = emptySet(),
) {
    companion object {
        val EMPTY = MailReadState()
    }
}
