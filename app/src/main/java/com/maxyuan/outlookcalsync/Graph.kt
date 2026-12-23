package com.maxyuan.outlookcalsync

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.Instant

/**
 * [needsUser] = true: 重试没有意义, 需要用户处理 (token 失效、权限、配置缺失)。
 * false: 网络/服务端的暂时性问题, 会自己恢复。
 */
class GraphException(
    message: String,
    val needsUser: Boolean = false,
    val statusCode: Int = 0,
) : Exception(message)

data class OutlookEvent(
    val id: String,
    val iCalUId: String,
    val subject: String,
    val startMillis: Long,
    val endMillis: Long,
    val isAllDay: Boolean,
    val location: String,
    val description: String,
    val reminderMinutes: Int?,
    val showAs: String,
    val response: String,
    val lastModified: String,
    val changeKey: String,
    /** Outlook 的分类标签，用于把事件分到不同的本地日历。 */
    val categories: List<String> = emptyList(),
    /** 来源日历 id 的短哈希, 用于区分同一个事件出现在不同日历里。 */
    val calHash: String = "",
    val joinUrl: String = "",
)

/** Outlook 里的一个日历。 */
data class OutlookCalendar(
    val id: String,
    val name: String,
    val displayName: String,
    val ownerAddress: String,
    val isDefault: Boolean,
    val canEdit: Boolean,
)

class GraphClient(
    private val store: SecureStore,
    private val checkCancelled: () -> Unit = {},
) {

    /** Exchanges the stored refresh token; persists the rotated one if the server returns it. */
    fun accessToken(scope: String = CALENDAR_SCOPE, forceRefresh: Boolean = false): String {
        val tenant = store.tenantId
        val client = store.clientId
        val rt = store.refreshToken
        if (tenant.isEmpty() || client.isEmpty() || rt.isEmpty()) {
            throw GraphException("Tenant ID / Client ID / refresh token 未填写完整", needsUser = true)
        }
        val cacheKey = "$tenant|$client|$scope"
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            synchronized(tokenCacheLock) {
                val cached = tokenCache[cacheKey]
                if (cached != null && now < cached.expiresAtMillis) {
                    return cached.token
                }
            }
        }
        val body = form(
            "client_id" to client,
            "grant_type" to "refresh_token",
            "refresh_token" to rt,
            "scope" to scope,
        )
        val resp = request(
            "https://login.microsoftonline.com/$tenant/oauth2/v2.0/token",
            method = "POST", body = body,
            contentType = "application/x-www-form-urlencoded",
        )
        val code = resp.code
        val json = runCatching { JSONObject(resp.body) }.getOrNull()
        if (code != 200 || json == null) {
            // 4xx 是凭据/配置被拒 (invalid_grant 等), 需要用户处理; 429/5xx 是服务端暂时问题
            throw GraphException("换取 token 失败 (HTTP $code): ${failureDetail(resp)}",
                needsUser = code in 400..499 && code != 429 && code != 408,
                statusCode = code)
        }
        val rotated = json.optNonNullString("refresh_token").takeIf { it.isNotEmpty() }
        rotated?.let { store.refreshToken = it }
        val access = json.getString("access_token")
        val expiresInSec = json.optLong("expires_in", 3600L).coerceAtLeast(180L)
        synchronized(tokenCacheLock) {
            tokenCache[cacheKey] = CachedAccessToken(access, System.currentTimeMillis() + (expiresInSec - 120L) * 1000L)
        }
        return access
    }

    private data class CachedAccessToken(val token: String, val expiresAtMillis: Long)

    companion object {
        const val CALENDAR_SCOPE = "https://graph.microsoft.com/Calendars.Read offline_access"
        const val MAIL_SCOPE = "https://graph.microsoft.com/Mail.Read offline_access"
        private const val PAGE_SIZE = 50
        private const val MAX_ATTACHMENT_BYTES = 25 * 1024 * 1024
        private val tokenCacheLock = Any()
        private val tokenCache = HashMap<String, CachedAccessToken>()

        fun clearTokenCache() = synchronized(tokenCacheLock) { tokenCache.clear() }
    }

    internal fun fetchMailFolders(token: String): List<MailFolder> = listOutlookMailFolders { url ->
        request(url, authToken = token)
    }

    internal fun fetchFolderMessages(
        token: String,
        folderId: String,
        folderPath: String,
        maxMessages: Int,
        includeBody: Boolean,
    ): List<FetchedMailMessage> = listOutlookFolderMessages(
        folderId = folderId,
        folderPath = folderPath,
        maxMessages = maxMessages,
        includeBody = includeBody,
    ) { url ->
        request(url, authToken = token)
    }

    internal fun fetchConversationMessages(
        token: String,
        conversationId: String,
        folderLabelsById: Map<String, String>,
        deletedItemsFolderId: String = "",
        sentItemsFolderId: String = "",
        preferredFolderIds: Set<String> = emptySet(),
        preserveMessageId: String = "",
    ): List<FetchedMailMessage> = listOutlookConversationMessages(
        conversationId = conversationId,
        folderLabelsById = folderLabelsById,
        deletedItemsFolderId = deletedItemsFolderId,
        sentItemsFolderId = sentItemsFolderId,
        preferredFolderIds = preferredFolderIds,
        preserveMessageId = preserveMessageId,
    ) { url ->
        request(url, authToken = token)
    }

    internal fun fetchWellKnownFolder(token: String, wellKnownName: String): Pair<String, String>? =
        fetchWellKnownMailFolder(wellKnownName) { url ->
            request(url, authToken = token)
        }

    internal fun fetchMessageBody(token: String, messageId: String): MailBody = fetchOutlookMessageBody(messageId) { url ->
        request(url, authToken = token)
    }

    internal fun fetchMessageAttachments(token: String, messageId: String): List<MailAttachmentMeta> =
        listOutlookMessageAttachments(messageId) { url ->
            request(url, authToken = token)
        }

    internal fun downloadAttachmentBytes(token: String, messageId: String, attachmentId: String): ByteArray {
        val url = "https://graph.microsoft.com/v1.0/me/messages/${encPath(messageId)}/attachments/${encPath(attachmentId)}/\$value"
        var attempt = 0
        while (true) {
            checkCancelled()
            val outcome = runCatching { downloadBytesOnce(url, token) }
            val result = outcome.getOrNull()
            val error = outcome.exceptionOrNull()
            val retryable = if (result != null) RetryPolicy.isRetryableStatus(result.code)
            else RetryPolicy.isRetryableError(error!!)
            if (!retryable || attempt >= RetryPolicy.MAX_RETRIES_PER_REQUEST) {
                if (error != null) throw error
                val r = result!!
                if (r.code != 200) {
                    throw GraphException(
                        "下载附件失败 (HTTP ${r.code}): ${failureDetail(HttpResult(r.code, r.errorBody, r.requestId))}",
                        needsUser = r.code == 401 || r.code == 403,
                        statusCode = r.code,
                    )
                }
                return r.bytes
            }
            attempt++
            val wait = RetryPolicy.delayMs(attempt, result?.retryAfterSeconds, Math.random())
            checkCancelled()
            Thread.sleep(wait)
        }
    }

    private data class BinaryHttpResult(
        val code: Int,
        val bytes: ByteArray,
        val errorBody: String,
        val requestId: String,
        val retryAfterSeconds: Long?,
    )

    private fun downloadBytesOnce(url: String, authToken: String): BinaryHttpResult {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = "GET"
            c.connectTimeout = 20_000
            c.readTimeout = 45_000
            c.setRequestProperty("Authorization", "Bearer $authToken")
            c.connect()
            val code = c.responseCode
            val requestId = c.getHeaderField("request-id") ?: c.getHeaderField("x-ms-request-id")
                ?: c.getHeaderField("client-request-id") ?: ""
            val retryAfter = RetryPolicy.parseRetryAfter(c.getHeaderField("Retry-After"))
            if (code in 200..299) {
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                var total = 0
                c.inputStream.use { input ->
                    while (true) {
                        checkCancelled()
                        val read = input.read(buf)
                        if (read <= 0) break
                        total += read
                        if (total > MAX_ATTACHMENT_BYTES) {
                            throw GraphException("附件超过 25 MB，暂不支持直接下载", needsUser = false)
                        }
                        out.write(buf, 0, read)
                    }
                }
                return BinaryHttpResult(code, out.toByteArray(), "", requestId, retryAfter)
            } else {
                val text = c.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
                return BinaryHttpResult(code, ByteArray(0), text, requestId, retryAfter)
            }
        } finally {
            c.disconnect()
        }
    }

    /** 列出该账号下所有日历（含别人共享给你的）。只读，同一账号 scope 已覆盖。 */
    fun fetchCalendars(token: String): List<OutlookCalendar> = listOutlookCalendars { url ->
        request(url, authToken = token)
    }

    fun fetchEvents(
        token: String,
        calendarId: String,
        start: Instant,
        end: Instant,
        calendarName: String = "",
        isDefaultCalendar: Boolean = true,
    ): List<OutlookEvent> {
        val select = "id,iCalUId,subject,start,end,isAllDay,isCancelled,location,categories," +
            "isReminderOn,reminderMinutesBeforeStart,showAs,responseStatus,lastModifiedDateTime,changeKey,organizer,onlineMeeting" +
            if (isDefaultCalendar) "" else ",body"
        var url: String? = "https://graph.microsoft.com/v1.0/me/calendars/${enc(calendarId)}/calendarView" +
            "?startDateTime=${enc(start.toString())}&endDateTime=${enc(end.toString())}" +
            "&\$select=${enc(select)}&\$top=$PAGE_SIZE"

        val out = ArrayList<OutlookEvent>()
        var pages = 0
        val cHash = sourceCalendarHash(calendarId)
        val calLabel = if (calendarName.isNotEmpty()) "「$calendarName」" else ""
        val prefer = if (isDefaultCalendar) "outlook.timezone=\"UTC\""
        else "outlook.timezone=\"UTC\", outlook.body-content-type=\"text\""
        while (url != null) {
            if (++pages > 200) throw GraphException("分页异常: 日历${calLabel}超过 200 页")
            val resp = request(url, headers = mapOf("Prefer" to prefer),
                authToken = token)
            if (resp.code != 200) throw GraphException(
                "读取日历${calLabel}失败 (HTTP ${resp.code}) 第 $pages 页: ${failureDetail(resp)}",
                needsUser = resp.code == 401 || resp.code == 403,
                statusCode = resp.code)
            val json = JSONObject(resp.body)
            val arr: JSONArray = json.getJSONArray("value")
            for (i in 0 until arr.length()) parse(arr.getJSONObject(i), cHash, isDefaultCalendar)?.let(out::add)
            url = json.optNonNullString("@odata.nextLink").takeIf { it.isNotBlank() }
        }
        return out
    }

    private fun parse(o: JSONObject, calendarHash: String = "", isDefaultCalendar: Boolean = true): OutlookEvent? {
        if (o.optBoolean("isCancelled")) return null
        val allDay = o.optBoolean("isAllDay")
        val organizerName = o.optJSONObject("organizer")?.optJSONObject("emailAddress")?.optNonNullString("name") ?: ""
        val joinUrl = o.optJSONObject("onlineMeeting")?.optNonNullString("joinUrl") ?: ""
        val bodyObj = o.optJSONObject("body")
        val bodyContent = bodyObj?.optNonNullString("content") ?: ""
        val bodyIsHtml = bodyObj?.optNonNullString("contentType").equals("html", ignoreCase = true)
        val formatted = EventFormatter.format(
            rawSubject = o.optNonNullString("subject"),
            organizerName = organizerName,
            bodyContent = bodyContent,
            bodyIsHtml = bodyIsHtml,
            isDefaultCalendar = isDefaultCalendar,
        )
        return OutlookEvent(
            id = o.getString("id"),
            iCalUId = o.optNonNullString("iCalUId").ifEmpty { o.getString("id") },
            subject = formatted.subject,
            startMillis = utcMillis(o.getJSONObject("start").getString("dateTime")),
            endMillis = utcMillis(o.getJSONObject("end").getString("dateTime")),
            isAllDay = allDay,
            location = o.optJSONObject("location")?.optNonNullString("displayName") ?: "",
            description = formatted.description,
            reminderMinutes = if (isDefaultCalendar && o.optBoolean("isReminderOn") && !o.isNull("reminderMinutesBeforeStart"))
                o.getInt("reminderMinutesBeforeStart") else null,
            showAs = o.optNonNullString("showAs"),
            response = o.optJSONObject("responseStatus")?.optNonNullString("response") ?: "",
            lastModified = o.optNonNullString("lastModifiedDateTime"),
            changeKey = o.optNonNullString("changeKey"),
            categories = o.optJSONArray("categories")?.let { arr ->
                (0 until arr.length()).mapNotNull {
                    if (arr.isNull(it)) null else arr.optString(it).takeIf { s -> s.isNotBlank() }
                }
            } ?: emptyList(),
            calHash = calendarHash,
            joinUrl = joinUrl,
        )
    }

    private fun utcMillis(dateTime: String): Long =
        Instant.parse(dateTime.substringBefore('.').let { if (it.endsWith("Z")) it else "${it}Z" }).toEpochMilli()

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
    private fun form(vararg p: Pair<String, String>) = p.joinToString("&") { "${enc(it.first)}=${enc(it.second)}" }

    /**
     * 带重试的请求: 502/503/504/429 和超时、连接类 IO 错误最多重试 [RetryPolicy.MAX_RETRIES_PER_REQUEST] 次。
     * 其它状态码(含 4xx、500)原样返回, 由调用方判断。
     */
    private fun request(
        url: String,
        method: String = "GET",
        body: String? = null,
        contentType: String? = null,
        headers: Map<String, String> = emptyMap(),
        authToken: String? = null,
    ): HttpResult {
        // 只对 GET 做请求级重试，换 token 的 POST 失败交给上层处理。
        val maxRetries = if (method == "GET") RetryPolicy.MAX_RETRIES_PER_REQUEST else 0
        var attempt = 0
        while (true) {
            checkCancelled()
            val outcome = runCatching { requestOnce(url, method, body, contentType, headers, authToken) }
            val result = outcome.getOrNull()
            val error = outcome.exceptionOrNull()

            val retryable = if (result != null) RetryPolicy.isRetryableStatus(result.code)
            else RetryPolicy.isRetryableError(error!!)
            if (!retryable || attempt >= maxRetries) {
                return result ?: throw error!!
            }

            attempt++
            val wait = RetryPolicy.delayMs(attempt, result?.retryAfterSeconds, Math.random())
            checkCancelled()
            Thread.sleep(wait)
        }
    }

    /** 发一次请求，不记录 URL、响应体或令牌。 */
    private fun requestOnce(
        url: String,
        method: String,
        body: String?,
        contentType: String?,
        headers: Map<String, String>,
        authToken: String?,
    ): HttpResult {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = 20_000
            c.readTimeout = 30_000
            authToken?.let { c.setRequestProperty("Authorization", "Bearer $it") }
            contentType?.let { c.setRequestProperty("Content-Type", it) }
            headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
            if (body != null) c.doOutput = true

            c.connect()

            if (body != null) {
                c.outputStream.use { it.write(body.toByteArray()) }
            }

            val code = c.responseCode

            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() } ?: ""

            // Graph 用 request-id, 微软登录接口用 x-ms-request-id
            val requestId = c.getHeaderField("request-id") ?: c.getHeaderField("x-ms-request-id")
                ?: c.getHeaderField("client-request-id") ?: ""
            val retryAfter = RetryPolicy.parseRetryAfter(c.getHeaderField("Retry-After"))
            return HttpResult(code, text, requestId, retryAfter)
        } finally {
            c.disconnect()
        }
    }
}

data class HttpResult(val code: Int, val body: String, val requestId: String, val retryAfterSeconds: Long? = null)

internal fun JSONObject.optNonNullString(name: String): String =
    if (isNull(name)) "" else optString(name)

internal fun encPath(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

/** Graph 的 calendar 资源使用 name，而不是 displayName。按服务器返回的链接分页。 */
internal fun listOutlookCalendars(fetchPage: (String) -> HttpResult): List<OutlookCalendar> {
    var url: String? = "https://graph.microsoft.com/v1.0/me/calendars"
    val out = ArrayList<OutlookCalendar>()
    var pages = 0
    while (url != null) {
        if (++pages > 10) throw GraphException("分页异常: 日历列表超过 10 页")
        val resp = fetchPage(url)
        if (resp.code != 200) throw GraphException(
            "列出日历失败 (HTTP ${resp.code}): ${failureDetail(resp)}",
            needsUser = resp.code == 401 || resp.code == 403,
            statusCode = resp.code)
        val json = JSONObject(resp.body)
        val items = json.getJSONArray("value")
        for (i in 0 until items.length()) {
            val calendar = items.getJSONObject(i)
            val name = calendar.optNonNullString("name")
            out += OutlookCalendar(
                id = calendar.getString("id"),
                name = name,
                displayName = name.ifBlank { "(未命名日历)" },
                ownerAddress = calendar.optJSONObject("owner")?.optNonNullString("address") ?: "",
                isDefault = calendar.optBoolean("isDefaultCalendar"),
                canEdit = calendar.optBoolean("canEdit", true),
            )
        }
        url = json.optNonNullString("@odata.nextLink").takeIf { it.isNotBlank() }
    }
    return out
}

/** 只保留结构化错误码和 request-id；不把原始响应、错误描述或用户资料写进状态栏和通知。 */
internal fun failureDetail(r: HttpResult): String {
    val code = runCatching {
        val error = JSONObject(r.body).opt("error")
        when (error) {
            is JSONObject -> error.optString("code")
            is String -> error
            else -> null
        }
    }.getOrNull()?.takeIf { it.matches(Regex("[A-Za-z][A-Za-z0-9_.-]{0,99}")) }
    val requestId = r.requestId.takeIf { it.matches(Regex("[A-Za-z0-9_.:-]{1,128}")) }
    val parts = buildList {
        if (code != null) add(code)
        if (requestId != null) add("request-id=$requestId")
    }
    return parts.joinToString(" | ")
}
