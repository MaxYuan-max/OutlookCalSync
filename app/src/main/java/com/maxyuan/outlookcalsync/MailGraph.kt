package com.maxyuan.outlookcalsync

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.time.Instant

private const val FOLDER_SELECT =
    "id,displayName,parentFolderId,childFolderCount,unreadItemCount,totalItemCount,isHidden"
private const val MESSAGE_SELECT_BASE =
    "id,conversationId,subject,bodyPreview,receivedDateTime,sentDateTime,lastModifiedDateTime,changeKey," +
        "isRead,importance,hasAttachments,from,toRecipients,ccRecipients,webLink,flag"
private const val CONVERSATION_SELECT =
    "$MESSAGE_SELECT_BASE,parentFolderId,isDraft,internetMessageId,body,uniqueBody"
private const val ATTACHMENT_SELECT = "id,name,contentType,size,isInline,contentId"

private const val MAX_FOLDER_DEPTH = 6
private const val MAX_TOTAL_FOLDERS = 500
private const val MAX_FOLDER_PAGES = 20

/** 列出账号下全部可见邮件文件夹（含嵌套子文件夹），展开成带层级路径的有序列表。 */
internal fun listOutlookMailFolders(fetchPage: (String) -> HttpResult): List<MailFolder> {
    val out = ArrayList<MailFolder>()
    val visited = HashSet<String>()

    fun walk(startUrl: String, parentPath: String, depth: Int) {
        if (depth > MAX_FOLDER_DEPTH || out.size >= MAX_TOTAL_FOLDERS) return
        val levelItems = ArrayList<MailFolder>()
        var url: String? = startUrl
        var pages = 0
        while (url != null) {
            if (++pages > MAX_FOLDER_PAGES) throw GraphException("分页异常: 邮件文件夹列表超过 $MAX_FOLDER_PAGES 页")
            val resp = fetchPage(url)
            if (resp.code != 200) throw GraphException(
                "列出邮件文件夹失败 (HTTP ${resp.code}): ${failureDetail(resp)}",
                needsUser = resp.code == 401 || resp.code == 403,
                statusCode = resp.code,
            )
            val json = JSONObject(resp.body)
            val arr = json.optJSONArray("value") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optBoolean("isHidden", false)) continue
                val id = o.optNonNullString("id")
                if (id.isEmpty() || !visited.add(id)) continue
                val name = o.optNonNullString("displayName").ifBlank { "(未命名文件夹)" }
                val fullPath = if (parentPath.isEmpty()) name else "$parentPath / $name"
                levelItems += MailFolder(
                    id = id,
                    displayName = name,
                    parentFolderId = o.optNonNullString("parentFolderId"),
                    fullPath = fullPath,
                    depth = depth,
                    childFolderCount = o.optInt("childFolderCount", 0),
                    unreadItemCount = o.optInt("unreadItemCount", 0),
                    totalItemCount = o.optInt("totalItemCount", 0),
                )
            }
            url = json.optNonNullString("@odata.nextLink").takeIf { it.isNotBlank() }
        }
        levelItems.sortBy { it.displayName.lowercase() }
        for (folder in levelItems) {
            if (out.size >= MAX_TOTAL_FOLDERS) return
            out += folder
            if (folder.childFolderCount > 0 && depth < MAX_FOLDER_DEPTH) {
                val childUrl = "https://graph.microsoft.com/v1.0/me/mailFolders/${encPath(folder.id)}/childFolders" +
                    "?\$top=100&\$select=${encQuery(FOLDER_SELECT)}"
                walk(childUrl, folder.fullPath, depth + 1)
            }
        }
    }

    val rootUrl = "https://graph.microsoft.com/v1.0/me/mailFolders?\$top=100&\$select=${encQuery(FOLDER_SELECT)}"
    walk(rootUrl, "", 0)
    return out
}

/** 拉取指定文件夹内最新 [maxMessages] 封邮件（按接收时间倒序）。 */
internal fun listOutlookFolderMessages(
    folderId: String,
    folderPath: String,
    maxMessages: Int,
    includeBody: Boolean,
    fetchPage: (String) -> HttpResult,
): List<FetchedMailMessage> {
    val limit = maxMessages.coerceIn(1, 200)
    val pageSize = minOf(limit, 50)
    val select = if (includeBody) "$MESSAGE_SELECT_BASE,body,uniqueBody" else MESSAGE_SELECT_BASE
    var url: String? = "https://graph.microsoft.com/v1.0/me/mailFolders/${encPath(folderId)}/messages" +
        "?\$top=$pageSize&\$orderby=${encQuery("receivedDateTime desc")}&\$select=${encQuery(select)}"

    val out = ArrayList<FetchedMailMessage>(limit)
    val folderLabel = if (folderPath.isNotEmpty()) "「$folderPath」" else ""
    var pages = 0
    while (url != null && out.size < limit) {
        if (++pages > 10) break
        val resp = fetchPage(url)
        if (resp.code != 200) throw GraphException(
            "读取文件夹${folderLabel}邮件失败 (HTTP ${resp.code}): ${failureDetail(resp)}",
            needsUser = resp.code == 401 || resp.code == 403,
            statusCode = resp.code,
        )
        val json = JSONObject(resp.body)
        val arr = json.optJSONArray("value") ?: JSONArray()
        for (i in 0 until arr.length()) {
            if (out.size >= limit) break
            val o = arr.optJSONObject(i) ?: continue
            parseMailMessage(o, folderId, folderPath, includeBody)?.let(out::add)
        }
        url = json.optNonNullString("@odata.nextLink").takeIf { it.isNotBlank() }
    }
    return out
}

/**
 * 跨文件夹补全同一 [conversationId] 的完整对话（含 Sent Items 及其他文件夹往来）。
 * 注意：Graph 禁止 `$filter=conversationId eq '...'` 与 `$orderby` 组合（会报 InefficientFilter），
 * 因此必须省略 `$orderby` 并在客户端按时间排序，同时过滤草稿、已删除邮件及同邮件跨文件夹副本。
 */
internal fun listOutlookConversationMessages(
    conversationId: String,
    folderLabelsById: Map<String, String>,
    deletedItemsFolderId: String = "",
    sentItemsFolderId: String = "",
    preferredFolderIds: Set<String> = emptySet(),
    preserveMessageId: String = "",
    maxMessages: Int = 80,
    fetchPage: (String) -> HttpResult,
): List<FetchedMailMessage> {
    if (conversationId.isBlank()) return emptyList()
    val limit = maxMessages.coerceIn(1, 200)
    val pageSize = minOf(limit, 50)
    val escapedCid = conversationId.replace("'", "''")
    var url: String? = "https://graph.microsoft.com/v1.0/me/messages" +
        "?\$filter=${encQuery("conversationId eq '$escapedCid'")}" +
        "&\$top=$pageSize&\$select=${encQuery(CONVERSATION_SELECT)}"

    data class RawEntry(val msg: FetchedMailMessage, val internetMessageId: String)

    val raw = ArrayList<RawEntry>()
    val seenIds = HashSet<String>()
    var pages = 0
    while (url != null && raw.size < limit) {
        if (++pages > 4) break
        val resp = fetchPage(url)
        if (resp.code != 200) throw GraphException(
            "拉取跨文件夹对话失败 (HTTP ${resp.code}): ${failureDetail(resp)}",
            needsUser = resp.code == 401 || resp.code == 403,
            statusCode = resp.code,
        )
        val json = JSONObject(resp.body)
        val arr = json.optJSONArray("value") ?: JSONArray()
        for (i in 0 until arr.length()) {
            if (raw.size >= limit) break
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optNonNullString("id")
            if (id.isEmpty() || !seenIds.add(id)) continue
            if (o.optBoolean("isDraft", false) && id != preserveMessageId) continue
            val parentFolderId = o.optNonNullString("parentFolderId")
            val isDeleted = deletedItemsFolderId.isNotEmpty() && parentFolderId == deletedItemsFolderId
            if (isDeleted && id != preserveMessageId && parentFolderId !in preferredFolderIds) continue
            val folderPath = folderLabelsById[parentFolderId]
                ?: if (sentItemsFolderId.isNotEmpty() && parentFolderId == sentItemsFolderId) "已发送" else "其他文件夹"
            val parsed = parseMailMessage(o, parentFolderId, folderPath, includeBody = true) ?: continue
            raw += RawEntry(parsed, o.optNonNullString("internetMessageId").trim().lowercase())
        }
        url = json.optNonNullString("@odata.nextLink").takeIf { it.isNotBlank() }
    }

    // 同一封邮件发给含自己的邮件组时，会在「已发送」与「收件箱」各存一份相同 internetMessageId，去重保留优先目录副本。
    fun priority(entry: RawEntry): Int = when {
        entry.msg.id == preserveMessageId -> 3
        entry.msg.folderId in preferredFolderIds -> 2
        sentItemsFolderId.isNotEmpty() && entry.msg.folderId == sentItemsFolderId -> 1
        else -> 0
    }

    val dedupByInternetId = LinkedHashMap<String, RawEntry>()
    val result = ArrayList<FetchedMailMessage>(raw.size)
    for (entry in raw) {
        val key = entry.internetMessageId
        if (key.isEmpty()) {
            result += entry.msg
        } else {
            val prev = dedupByInternetId[key]
            if (prev == null || priority(entry) > priority(prev)) {
                dedupByInternetId[key] = entry
            }
        }
    }
    for (entry in dedupByInternetId.values) {
        result += entry.msg
    }
    result.sortWith(compareBy<FetchedMailMessage> { it.receivedMillis }.thenBy { it.id })
    return result
}

internal fun fetchWellKnownMailFolder(
    wellKnownName: String,
    fetch: (String) -> HttpResult,
): Pair<String, String>? {
    val url = "https://graph.microsoft.com/v1.0/me/mailFolders/${encPath(wellKnownName)}?\$select=id,displayName"
    val resp = fetch(url)
    if (resp.code == 404) return null
    if (resp.code != 200) throw GraphException(
        "查询目录 $wellKnownName 失败 (HTTP ${resp.code}): ${failureDetail(resp)}",
        needsUser = resp.code == 401 || resp.code == 403,
        statusCode = resp.code,
    )
    val json = JSONObject(resp.body)
    val id = json.optNonNullString("id")
    if (id.isEmpty()) return null
    return id to json.optNonNullString("displayName")
}

internal fun fetchOutlookMessageBody(messageId: String, fetch: (String) -> HttpResult): MailBody {
    val url = "https://graph.microsoft.com/v1.0/me/messages/${encPath(messageId)}?\$select=id,body,uniqueBody"
    val resp = fetch(url)
    if (resp.code != 200) throw GraphException(
        "读取邮件正文失败 (HTTP ${resp.code}): ${failureDetail(resp)}",
        needsUser = resp.code == 401 || resp.code == 403,
        statusCode = resp.code,
    )
    val json = JSONObject(resp.body)
    return parseMailBody(json.optJSONObject("body"), json.optJSONObject("uniqueBody")) ?: MailBody("text", "")
}

internal fun listOutlookMessageAttachments(
    messageId: String,
    fetchPage: (String) -> HttpResult,
): List<MailAttachmentMeta> {
    var url: String? = "https://graph.microsoft.com/v1.0/me/messages/${encPath(messageId)}/attachments" +
        "?\$top=50&\$select=${encQuery(ATTACHMENT_SELECT)}"
    val out = ArrayList<MailAttachmentMeta>()
    var pages = 0
    while (url != null) {
        if (++pages > 5) break
        val resp = fetchPage(url)
        if (resp.code != 200) throw GraphException(
            "读取附件列表失败 (HTTP ${resp.code}): ${failureDetail(resp)}",
            needsUser = resp.code == 401 || resp.code == 403,
            statusCode = resp.code,
        )
        val json = JSONObject(resp.body)
        val arr = json.optJSONArray("value") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optNonNullString("id")
            if (id.isEmpty()) continue
            out += MailAttachmentMeta(
                id = id,
                name = o.optNonNullString("name").ifBlank { "attachment" },
                contentType = o.optNonNullString("contentType").ifBlank { "application/octet-stream" },
                size = o.optLong("size", 0L).coerceAtLeast(0L),
                isInline = o.optBoolean("isInline", false),
                contentId = o.optNonNullString("contentId").trim('<', '>'),
            )
        }
        url = json.optNonNullString("@odata.nextLink").takeIf { it.isNotBlank() }
    }
    return out
}

internal fun parseMailMessage(
    o: JSONObject,
    folderId: String,
    folderPath: String,
    includeBody: Boolean,
): FetchedMailMessage? {
    val id = o.optNonNullString("id")
    if (id.isEmpty()) return null
    val fromEmail = o.optJSONObject("from")?.optJSONObject("emailAddress")
    val fromAddress = fromEmail?.optNonNullString("address") ?: ""
    val fromName = fromEmail?.optNonNullString("name")?.ifBlank { fromAddress } ?: fromAddress
    val flagStatus = o.optJSONObject("flag")?.optNonNullString("flagStatus") ?: ""
    val receivedIso = o.optNonNullString("receivedDateTime").ifBlank { o.optNonNullString("sentDateTime") }
    return FetchedMailMessage(
        id = id,
        folderId = folderId,
        folderPath = folderPath,
        conversationId = o.optNonNullString("conversationId"),
        subject = o.optNonNullString("subject").ifBlank { "(无主题)" },
        bodyPreview = o.optNonNullString("bodyPreview").replace(Regex("\\s+"), " ").trim(),
        receivedMillis = parseIsoMillis(receivedIso),
        lastModified = o.optNonNullString("lastModifiedDateTime"),
        changeKey = o.optNonNullString("changeKey"),
        isReadRemote = o.optBoolean("isRead", false),
        importance = o.optNonNullString("importance").ifBlank { "normal" },
        hasAttachments = o.optBoolean("hasAttachments", false),
        fromName = fromName.ifBlank { "(未知发件人)" },
        fromAddress = fromAddress,
        toRecipients = formatRecipients(o.optJSONArray("toRecipients")),
        ccRecipients = formatRecipients(o.optJSONArray("ccRecipients")),
        webLink = o.optNonNullString("webLink"),
        isFlagged = flagStatus.equals("flagged", ignoreCase = true),
        body = if (includeBody) parseMailBody(o.optJSONObject("body"), o.optJSONObject("uniqueBody")) else null,
    )
}

private fun parseMailBody(bodyObj: JSONObject?, uniqueBodyObj: JSONObject? = null): MailBody? {
    if (bodyObj == null && uniqueBodyObj == null) return null
    val base = bodyObj ?: uniqueBodyObj!!
    val type = if (base.optNonNullString("contentType").equals("html", ignoreCase = true)) "html" else "text"
    val content = base.optNonNullString("content")
    val uniqueType = if (uniqueBodyObj != null) {
        if (uniqueBodyObj.optNonNullString("contentType").equals("html", ignoreCase = true)) "html" else "text"
    } else {
        ""
    }
    val uniqueContent = uniqueBodyObj?.optNonNullString("content") ?: ""
    return MailBody(type, content, uniqueType, uniqueContent)
}

private fun formatRecipients(arr: JSONArray?): String {
    if (arr == null || arr.length() == 0) return ""
    val out = ArrayList<String>(arr.length())
    for (i in 0 until arr.length()) {
        val email = arr.optJSONObject(i)?.optJSONObject("emailAddress") ?: continue
        val name = email.optNonNullString("name").trim()
        val addr = email.optNonNullString("address").trim()
        val item = when {
            name.isNotEmpty() && addr.isNotEmpty() && !name.equals(addr, ignoreCase = true) -> "$name <$addr>"
            name.isNotEmpty() -> name
            addr.isNotEmpty() -> addr
            else -> ""
        }
        if (item.isNotEmpty()) out += item
    }
    return out.joinToString(", ")
}

private fun parseIsoMillis(iso: String): Long {
    if (iso.isBlank()) return 0L
    return runCatching { Instant.parse(iso).toEpochMilli() }.getOrElse {
        runCatching {
            val normalized = iso.substringBefore('.').let { if (it.endsWith("Z")) it else "${it}Z" }
            Instant.parse(normalized).toEpochMilli()
        }.getOrDefault(0L)
    }
}

private fun encQuery(s: String): String = URLEncoder.encode(s, "UTF-8")
