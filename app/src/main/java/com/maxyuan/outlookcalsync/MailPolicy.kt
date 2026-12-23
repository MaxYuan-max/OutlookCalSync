package com.maxyuan.outlookcalsync

import java.security.MessageDigest
import java.util.Locale

internal data class MailMergeOutcome(
    val snapshot: MailSnapshot,
    val readState: MailReadState,
    val newlyArrivedUnread: List<CachedMailMessage>,
)

internal data class MailThread(
    val threadKey: String,
    /** 按时间从旧到新排列的同对话邮件。 */
    val messages: List<CachedMailMessage>,
    val unreadCount: Int,
) {
    val latest: CachedMailMessage get() = messages.last()
    val isRead: Boolean get() = unreadCount == 0
    val hasAttachments: Boolean get() = messages.any { it.hasAttachments }
    val isHighImportance: Boolean get() = messages.any { it.importance.equals("high", ignoreCase = true) }
    val isFlagged: Boolean get() = messages.any { it.isFlagged }
    val folderIds: Set<String> get() = messages.mapTo(LinkedHashSet()) { it.folderId }
}

internal object MailPolicy {
    const val DEFAULT_MAX_PER_FOLDER = 50
    val MAX_PER_FOLDER_OPTIONS = listOf(25, 50, 100)
    private val REMOTE_IMG_REGEX = Regex("""<img\b[^>]*\bsrc\s*=\s*['"]?\s*https?://""", RegexOption.IGNORE_CASE)
    private val CID_SRC_REGEX = Regex("""(['"])cid:([^'"]+)\1""", RegexOption.IGNORE_CASE)

    fun isEffectivelyRead(msg: CachedMailMessage, readState: MailReadState): Boolean = when {
        msg.id in readState.localUnreadIds -> false
        msg.id in readState.localReadIds -> true
        else -> msg.isReadRemote
    }

    fun markRead(readState: MailReadState, ids: Collection<String>): MailReadState {
        if (ids.isEmpty()) return readState
        return readState.copy(
            localReadIds = readState.localReadIds + ids,
            localUnreadIds = readState.localUnreadIds - ids.toSet(),
        )
    }

    fun markUnread(readState: MailReadState, ids: Collection<String>): MailReadState {
        if (ids.isEmpty()) return readState
        return readState.copy(
            localReadIds = readState.localReadIds - ids.toSet(),
            localUnreadIds = readState.localUnreadIds + ids,
        )
    }

    fun unreadCount(
        messages: List<CachedMailMessage>,
        readState: MailReadState,
        folderId: String? = null,
    ): Int = messages.count { msg ->
        (folderId == null || msg.folderId == folderId) && !isEffectivelyRead(msg, readState)
    }

    fun filterMessages(
        messages: List<CachedMailMessage>,
        readState: MailReadState,
        folderId: String?,
        unreadOnly: Boolean,
        query: String,
    ): List<CachedMailMessage> {
        val q = query.trim().lowercase(Locale.ROOT)
        return messages.filter { msg ->
            if (folderId != null && msg.folderId != folderId) return@filter false
            if (unreadOnly && isEffectivelyRead(msg, readState)) return@filter false
            if (q.isNotEmpty() && !matchesQuery(msg, q)) return@filter false
            true
        }
    }

    /** 按 Outlook 的 conversationId 归并对话，按最新回复倒序排列，对话内部按时间正序排列。 */
    fun groupIntoThreads(
        messages: List<CachedMailMessage>,
        readState: MailReadState,
        folderId: String?,
        unreadOnly: Boolean,
        query: String,
    ): List<MailThread> {
        val q = query.trim().lowercase(Locale.ROOT)
        val scoped = if (folderId == null) messages else messages.filter { it.folderId == folderId }
        val grouped = LinkedHashMap<String, ArrayList<CachedMailMessage>>()
        for (msg in scoped) {
            val key = msg.conversationId.ifBlank { msg.id }
            grouped.getOrPut(key) { ArrayList() }.add(msg)
        }
        val threads = ArrayList<MailThread>(grouped.size)
        for ((key, items) in grouped) {
            items.sortWith(compareBy<CachedMailMessage> { it.receivedMillis }.thenBy { it.id })
            val unread = items.count { !isEffectivelyRead(it, readState) }
            if (unreadOnly && unread == 0) continue
            if (q.isNotEmpty() && items.none { matchesQuery(it, q) }) continue
            threads += MailThread(threadKey = key, messages = items, unreadCount = unread)
        }
        threads.sortWith(
            compareByDescending<MailThread> { it.latest.receivedMillis }
                .thenBy { it.threadKey },
        )
        return threads
    }

    fun threadMessagesFor(
        allMessages: List<CachedMailMessage>,
        target: CachedMailMessage,
    ): List<CachedMailMessage> {
        if (target.conversationId.isBlank()) return listOf(target)
        val matches = allMessages
            .filter { it.conversationId == target.conversationId }
            .sortedWith(compareBy<CachedMailMessage> { it.receivedMillis }.thenBy { it.id })
        return if (matches.isEmpty()) listOf(target) else matches
    }

    /** 合并本地已选目录对话邮件与跨文件夹拉取结果：同 id 优先保留最新正文/元数据与已知目录路径，按时间正序排列。 */
    fun mergeThreadMessages(
        localMessages: List<CachedMailMessage>,
        crossFolderMessages: List<CachedMailMessage>,
    ): List<CachedMailMessage> {
        if (crossFolderMessages.isEmpty()) {
            return localMessages.distinctBy { it.id }
                .sortedWith(compareBy<CachedMailMessage> { it.receivedMillis }.thenBy { it.id })
        }
        val localById = localMessages.associateBy { it.id }
        val merged = LinkedHashMap<String, CachedMailMessage>(localMessages.size + crossFolderMessages.size)
        for (m in localMessages) merged[m.id] = m
        for (remote in crossFolderMessages) {
            val local = localById[remote.id]
            merged[remote.id] = if (local != null) {
                remote.copy(
                    folderId = local.folderId.ifBlank { remote.folderId },
                    folderPath = local.folderPath.ifBlank { remote.folderPath },
                    hasCachedBody = remote.hasCachedBody || local.hasCachedBody,
                )
            } else {
                remote
            }
        }
        return merged.values.sortedWith(compareBy<CachedMailMessage> { it.receivedMillis }.thenBy { it.id })
    }

    fun participantsLabel(thread: MailThread): String {
        val distinct = LinkedHashSet<String>()
        for (m in thread.messages) {
            val name = m.fromName.trim()
            if (name.isNotEmpty()) distinct += name
        }
        val list = distinct.toList()
        return when {
            list.isEmpty() -> "(未知发件人)"
            list.size <= 3 -> list.joinToString(", ")
            else -> "${list.take(2).joinToString(", ")}, ${list.last()} 等 ${list.size} 人"
        }
    }

    private fun matchesQuery(msg: CachedMailMessage, normalizedQuery: String): Boolean =
        msg.subject.lowercase(Locale.ROOT).contains(normalizedQuery) ||
            msg.fromName.lowercase(Locale.ROOT).contains(normalizedQuery) ||
            msg.fromAddress.lowercase(Locale.ROOT).contains(normalizedQuery) ||
            msg.bodyPreview.lowercase(Locale.ROOT).contains(normalizedQuery) ||
            msg.folderPath.lowercase(Locale.ROOT).contains(normalizedQuery)

    fun shortFolderLabel(folder: CachedMailFolder, allFolders: List<CachedMailFolder>): String {
        val leaf = folder.displayName.ifBlank { folder.fullPath.substringAfterLast(" / ") }
        val dup = allFolders.count { it.displayName.equals(leaf, ignoreCase = true) } > 1
        return if (dup) folder.fullPath.ifBlank { leaf } else leaf
    }

    /** 将指定目录移动到目标索引位置，保持其他目录相对顺序不变。 */
    fun reorderFolders(
        folders: List<CachedMailFolder>,
        folderId: String,
        targetIndex: Int,
    ): List<CachedMailFolder> {
        val curIdx = folders.indexOfFirst { it.id == folderId }
        if (curIdx < 0 || folders.size <= 1) return folders
        val clamped = targetIndex.coerceIn(0, folders.lastIndex)
        if (curIdx == clamped) return folders
        val mutable = ArrayList(folders)
        val item = mutable.removeAt(curIdx)
        mutable.add(clamped, item)
        return mutable
    }

    /** 将指定目录按相对偏移量移动（如 -1 前移、+1 后移）。 */
    fun moveFolderBy(
        folders: List<CachedMailFolder>,
        folderId: String,
        delta: Int,
    ): List<CachedMailFolder> {
        val curIdx = folders.indexOfFirst { it.id == folderId }
        if (curIdx < 0) return folders
        return reorderFolders(folders, folderId, curIdx + delta)
    }

    fun needsBodyFetch(
        fetched: FetchedMailMessage,
        previousById: Map<String, CachedMailMessage>,
        diskBodyExists: (String) -> Boolean,
    ): Boolean {
        if (fetched.body != null) return false
        val prev = previousById[fetched.id] ?: return true
        if (!prev.hasCachedBody || !diskBodyExists(fetched.id)) return true
        if (fetched.changeKey.isNotEmpty() && prev.changeKey.isNotEmpty() && fetched.changeKey != prev.changeKey) {
            return true
        }
        return false
    }

    fun toCached(msg: FetchedMailMessage, hasCachedBody: Boolean): CachedMailMessage = CachedMailMessage(
        id = msg.id,
        folderId = msg.folderId,
        folderPath = msg.folderPath,
        conversationId = msg.conversationId,
        subject = msg.subject,
        bodyPreview = msg.bodyPreview,
        receivedMillis = msg.receivedMillis,
        lastModified = msg.lastModified,
        changeKey = msg.changeKey,
        isReadRemote = msg.isReadRemote,
        importance = msg.importance,
        hasAttachments = msg.hasAttachments,
        fromName = msg.fromName,
        fromAddress = msg.fromAddress,
        toRecipients = msg.toRecipients,
        ccRecipients = msg.ccRecipients,
        webLink = msg.webLink,
        isFlagged = msg.isFlagged,
        hasCachedBody = hasCachedBody,
    )

    /**
     * 合并本轮邮件同步结果：
     * - 仅保留当前勾选的文件夹；
     * - 本轮成功拉取的文件夹用最新结果覆盖；
     * - 本轮部分失败的文件夹保留上次缓存，避免界面变空；
     * - 首次初始化的文件夹静默建基线，不弹历史未读轰炸；后续轮次仅对真正新到的未读邮件发出提醒。
     */
    fun mergeSyncResult(
        previousSnapshot: MailSnapshot,
        previousReadState: MailReadState,
        selectedFolders: List<CachedMailFolder>,
        succeededFolderIds: Set<String>,
        fetchedByFolder: Map<String, List<FetchedMailMessage>>,
        availableBodyIds: Set<String>,
        nowMillis: Long,
    ): MailMergeOutcome {
        val selectedIds = selectedFolders.mapTo(HashSet()) { it.id }
        val prevIds = previousSnapshot.messages.mapTo(HashSet()) { it.id }

        val keptFromPrevious = previousSnapshot.messages.filter {
            it.folderId in selectedIds && it.folderId !in succeededFolderIds
        }
        val fetchedCached = ArrayList<CachedMailMessage>()
        for (folderId in succeededFolderIds) {
            if (folderId !in selectedIds) continue
            val items = fetchedByFolder[folderId].orEmpty()
            for (msg in items) {
                fetchedCached += toCached(msg, hasCachedBody = msg.id in availableBodyIds)
            }
        }

        val merged = (keptFromPrevious + fetchedCached)
            .distinctBy { it.id }
            .sortedWith(
                compareByDescending<CachedMailMessage> { it.receivedMillis }
                    .thenBy { it.id },
            )
        val validIds = merged.mapTo(HashSet()) { it.id }

        val newlyArrivedUnread = fetchedCached
            .filter { msg ->
                msg.folderId in previousReadState.initializedFolderIds &&
                    msg.id !in prevIds &&
                    msg.id !in previousReadState.notifiedMessageIds &&
                    !isEffectivelyRead(msg, previousReadState)
            }
            .sortedByDescending { it.receivedMillis }

        val nextInitialized = (previousReadState.initializedFolderIds intersect selectedIds) +
            (succeededFolderIds intersect selectedIds)
        val nextNotified = ((previousReadState.notifiedMessageIds + fetchedCached.map { it.id }) intersect validIds)
        val nextReadState = MailReadState(
            localReadIds = previousReadState.localReadIds intersect validIds,
            localUnreadIds = previousReadState.localUnreadIds intersect validIds,
            initializedFolderIds = nextInitialized,
            notifiedMessageIds = nextNotified,
        )

        val orderedFolders = selectedFolders.distinctBy { it.id }
        return MailMergeOutcome(
            snapshot = MailSnapshot(nowMillis, orderedFolders, merged),
            readState = nextReadState,
            newlyArrivedUnread = newlyArrivedUnread,
        )
    }

    fun hasRemoteImages(html: String): Boolean = REMOTE_IMG_REGEX.containsMatchIn(html)

    fun replaceCidImages(html: String, cidToDataUri: Map<String, String>): String {
        if (cidToDataUri.isEmpty() || !html.contains("cid:", ignoreCase = true)) return html
        val normalizedMap = HashMap<String, String>(cidToDataUri.size * 2)
        for ((k, v) in cidToDataUri) {
            val clean = k.trim('<', '>').lowercase(Locale.ROOT)
            if (clean.isNotEmpty()) {
                normalizedMap[clean] = v
                normalizedMap[clean.substringBefore('@')] = v
            }
        }
        return CID_SRC_REGEX.replace(html) { match ->
            val quote = match.groupValues[1]
            val rawCid = match.groupValues[2].trim().lowercase(Locale.ROOT)
            val decoded = runCatching { java.net.URLDecoder.decode(rawCid, "UTF-8").lowercase(Locale.ROOT) }
                .getOrDefault(rawCid)
            val replacement = normalizedMap[rawCid]
                ?: normalizedMap[decoded]
                ?: normalizedMap[decoded.substringBefore('@')]
            if (replacement != null) "$quote$replacement$quote" else match.value
        }
    }

    fun wrapHtmlForMobile(rawHtml: String, darkSurface: Boolean = false): String {
        val bg = if (darkSurface) "#14161A" else "#FFFFFF"
        val fg = if (darkSurface) "#E5E7EB" else "#111827"
        val link = if (darkSurface) "#60A5FA" else "#2563EB"
        val quoteBorder = if (darkSurface) "#374151" else "#CBD5E1"
        val css = """
            <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=3.0">
            <style>
              html, body {
                margin: 0 !important;
                padding: 12px !important;
                background: $bg !important;
                color: $fg !important;
                font-family: -apple-system, Roboto, "Noto Sans CJK SC", sans-serif !important;
                font-size: 15px;
                line-height: 1.55;
                word-wrap: break-word;
                overflow-wrap: break-word;
              }
              img { max-width: 100% !important; height: auto !important; }
              table { max-width: 100% !important; border-collapse: collapse; }
              pre, code { white-space: pre-wrap !important; word-break: break-word !important; }
              a { color: $link; word-break: break-word; }
              blockquote { border-left: 3px solid $quoteBorder; margin: 8px 0; padding-left: 10px; opacity: 0.9; }
            </style>
        """.trimIndent()
        val hasHtmlTag = rawHtml.contains("<html", ignoreCase = true)
        return if (hasHtmlTag) {
            val headEndIdx = rawHtml.indexOf("</head>", ignoreCase = true)
            if (headEndIdx >= 0) {
                rawHtml.substring(0, headEndIdx) + css + rawHtml.substring(headEndIdx)
            } else {
                val headIdx = rawHtml.indexOf("<head>", ignoreCase = true)
                if (headIdx >= 0) {
                    rawHtml.substring(0, headIdx + 6) + css + rawHtml.substring(headIdx + 6)
                } else {
                    css + rawHtml
                }
            }
        } else {
            "<!DOCTYPE html><html><head><meta charset=\"utf-8\">$css</head><body>$rawHtml</body></html>"
        }
    }

    fun sanitizeFilename(raw: String): String {
        val leaf = raw.substringAfterLast('/').substringAfterLast('\\')
        val cleaned = leaf
            .replace("..", "_")
            .replace(Regex("[\\p{Cntrl}:*?\"<>|]"), "_")
            .trim()
            .trim('.', '_')
        return cleaned.ifEmpty { "attachment" }.take(120)
    }

    fun formatFileSize(bytes: Long): String = when {
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0)
        else -> String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0))
    }

    fun messageFileKey(messageId: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(messageId.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(32)
        for (i in 0 until 16) {
            val v = digest[i].toInt() and 0xFF
            sb.append(HEX[v ushr 4]).append(HEX[v and 0x0F])
        }
        return sb.toString()
    }

    private const val HEX = "0123456789abcdef"
}
