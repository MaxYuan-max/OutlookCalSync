package com.maxyuan.outlookcalsync

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal object MailStoreCodec {
    fun encodeSnapshot(snapshot: MailSnapshot): String {
        val folders = JSONArray()
        for (f in snapshot.folders) {
            folders.put(
                JSONObject()
                    .put("id", f.id)
                    .put("n", f.displayName)
                    .put("p", f.fullPath),
            )
        }
        val messages = JSONArray()
        for (m in snapshot.messages) {
            messages.put(encodeMessageJson(m))
        }
        return JSONObject()
            .put("updatedAt", snapshot.updatedAtMillis)
            .put("folders", folders)
            .put("messages", messages)
            .toString()
    }

    fun encodeMessageList(messages: List<CachedMailMessage>): String {
        val arr = JSONArray()
        for (m in messages) arr.put(encodeMessageJson(m))
        return arr.toString()
    }

    fun decodeMessageList(raw: String): List<CachedMailMessage> {
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.let(::decodeMessageJson)
            }
        }.getOrDefault(emptyList())
    }

    private fun encodeMessageJson(m: CachedMailMessage): JSONObject = JSONObject()
        .put("id", m.id)
        .put("fid", m.folderId)
        .put("fp", m.folderPath)
        .put("cid", m.conversationId)
        .put("s", m.subject)
        .put("pv", m.bodyPreview)
        .put("r", m.receivedMillis)
        .put("lm", m.lastModified)
        .put("ck", m.changeKey)
        .put("rd", m.isReadRemote)
        .put("imp", m.importance)
        .put("att", m.hasAttachments)
        .put("fn", m.fromName)
        .put("fa", m.fromAddress)
        .put("to", m.toRecipients)
        .put("cc", m.ccRecipients)
        .put("wl", m.webLink)
        .put("fl", m.isFlagged)
        .put("hb", m.hasCachedBody)

    private fun decodeMessageJson(o: JSONObject): CachedMailMessage? {
        val id = o.optNonNullString("id")
        if (id.isEmpty()) return null
        return CachedMailMessage(
            id = id,
            folderId = o.optNonNullString("fid"),
            folderPath = o.optNonNullString("fp"),
            conversationId = o.optNonNullString("cid"),
            subject = o.optNonNullString("s").ifBlank { "(无主题)" },
            bodyPreview = o.optNonNullString("pv"),
            receivedMillis = o.optLong("r", 0L),
            lastModified = o.optNonNullString("lm"),
            changeKey = o.optNonNullString("ck"),
            isReadRemote = o.optBoolean("rd", false),
            importance = o.optNonNullString("imp").ifBlank { "normal" },
            hasAttachments = o.optBoolean("att", false),
            fromName = o.optNonNullString("fn").ifBlank { "(未知发件人)" },
            fromAddress = o.optNonNullString("fa"),
            toRecipients = o.optNonNullString("to"),
            ccRecipients = o.optNonNullString("cc"),
            webLink = o.optNonNullString("wl"),
            isFlagged = o.optBoolean("fl", false),
            hasCachedBody = o.optBoolean("hb", false),
        )
    }

    fun decodeSnapshot(raw: String): MailSnapshot {
        if (raw.isBlank()) return MailSnapshot.EMPTY
        return runCatching {
            val root = JSONObject(raw)
            val fArr = root.optJSONArray("folders")
            val folders = if (fArr == null) emptyList() else {
                (0 until fArr.length()).mapNotNull { i ->
                    val o = fArr.optJSONObject(i) ?: return@mapNotNull null
                    val id = o.optNonNullString("id")
                    if (id.isEmpty()) return@mapNotNull null
                    CachedMailFolder(
                        id = id,
                        displayName = o.optNonNullString("n"),
                        fullPath = o.optNonNullString("p").ifBlank { o.optNonNullString("n") },
                    )
                }
            }
            val mArr = root.optJSONArray("messages")
            val messages = if (mArr == null) emptyList() else {
                (0 until mArr.length()).mapNotNull { i ->
                    mArr.optJSONObject(i)?.let(::decodeMessageJson)
                }
            }
            MailSnapshot(
                updatedAtMillis = root.optLong("updatedAt", 0L),
                folders = folders,
                messages = messages,
            )
        }.getOrDefault(MailSnapshot.EMPTY)
    }

    fun encodeReadState(state: MailReadState): String = JSONObject()
        .put("read", JSONArray(state.localReadIds.sorted()))
        .put("unread", JSONArray(state.localUnreadIds.sorted()))
        .put("initFolders", JSONArray(state.initializedFolderIds.sorted()))
        .put("notified", JSONArray(state.notifiedMessageIds.sorted()))
        .toString()

    fun decodeReadState(raw: String): MailReadState {
        if (raw.isBlank()) return MailReadState.EMPTY
        return runCatching {
            val root = JSONObject(raw)
            MailReadState(
                localReadIds = readStringSet(root.optJSONArray("read")),
                localUnreadIds = readStringSet(root.optJSONArray("unread")),
                initializedFolderIds = readStringSet(root.optJSONArray("initFolders")),
                notifiedMessageIds = readStringSet(root.optJSONArray("notified")),
            )
        }.getOrDefault(MailReadState.EMPTY)
    }

    fun encodeBody(body: MailBody): String = JSONObject()
        .put("t", body.contentType)
        .put("c", body.content)
        .apply {
            if (body.uniqueContent.isNotEmpty()) {
                put("ut", body.uniqueContentType.ifBlank { body.contentType })
                put("uc", body.uniqueContent)
            }
        }
        .toString()

    fun decodeBody(raw: String): MailBody? {
        if (raw.isBlank()) return null
        return runCatching {
            val o = JSONObject(raw)
            MailBody(
                contentType = o.optNonNullString("t").ifBlank { "text" },
                content = o.optNonNullString("c"),
                uniqueContentType = o.optNonNullString("ut"),
                uniqueContent = o.optNonNullString("uc"),
            )
        }.getOrNull()
    }

    fun encodeFolderDirectory(map: Map<String, String>): String {
        val obj = JSONObject()
        for ((k, v) in map) {
            if (k.isNotEmpty() && v.isNotEmpty()) obj.put(k, v)
        }
        return obj.toString()
    }

    fun decodeFolderDirectory(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        return runCatching {
            val obj = JSONObject(raw)
            val out = LinkedHashMap<String, String>(obj.length())
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = obj.optNonNullString(k)
                if (k.isNotEmpty() && v.isNotEmpty()) out[k] = v
            }
            out
        }.getOrDefault(emptyMap())
    }

    fun encodeAttachments(items: List<MailAttachmentMeta>): String {
        val arr = JSONArray()
        for (a in items) {
            arr.put(
                JSONObject()
                    .put("id", a.id)
                    .put("n", a.name)
                    .put("ct", a.contentType)
                    .put("sz", a.size)
                    .put("in", a.isInline)
                    .put("cid", a.contentId),
            )
        }
        return arr.toString()
    }

    fun decodeAttachments(raw: String): List<MailAttachmentMeta>? {
        if (raw.isBlank()) return null
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = o.optNonNullString("id")
                if (id.isEmpty()) return@mapNotNull null
                MailAttachmentMeta(
                    id = id,
                    name = o.optNonNullString("n").ifBlank { "attachment" },
                    contentType = o.optNonNullString("ct").ifBlank { "application/octet-stream" },
                    size = o.optLong("sz", 0L),
                    isInline = o.optBoolean("in", false),
                    contentId = o.optNonNullString("cid"),
                )
            }
        }.getOrNull()
    }

    fun encodeSelectedFolders(folders: List<CachedMailFolder>): String {
        val arr = JSONArray()
        for (f in folders) {
            arr.put(JSONObject().put("id", f.id).put("n", f.displayName).put("p", f.fullPath))
        }
        return arr.toString()
    }

    fun decodeSelectedFolders(raw: String): List<CachedMailFolder> {
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = o.optNonNullString("id")
                if (id.isEmpty()) return@mapNotNull null
                CachedMailFolder(
                    id = id,
                    displayName = o.optNonNullString("n"),
                    fullPath = o.optNonNullString("p").ifBlank { o.optNonNullString("n") },
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun readStringSet(arr: JSONArray?): Set<String> {
        if (arr == null || arr.length() == 0) return emptySet()
        val out = HashSet<String>(arr.length())
        for (i in 0 until arr.length()) {
            val s = arr.optString(i)
            if (s.isNotEmpty()) out += s
        }
        return out
    }
}

internal object MailStore {
    private const val SNAPSHOT_FILE = "mail_cache.json"
    private const val READ_STATE_FILE = "mail_read_state.json"
    private const val FOLDER_DIR_FILE = "mail_folder_dir.json"
    private const val BODIES_DIR = "mail_bodies"
    private const val THREADS_DIR = "mail_threads"
    private const val ATTACHMENTS_META_DIR = "mail_att_meta"
    private const val ATTACHMENTS_CACHE_DIR = "mail_attachments"
    private val lock = Any()

    fun loadSnapshot(context: Context): MailSnapshot = synchronized(lock) {
        val file = File(context.filesDir, SNAPSHOT_FILE)
        if (!file.isFile) return MailSnapshot.EMPTY
        MailStoreCodec.decodeSnapshot(runCatching { file.readText(Charsets.UTF_8) }.getOrNull().orEmpty())
    }

    fun saveSnapshot(context: Context, snapshot: MailSnapshot) = synchronized(lock) {
        writeAtomic(File(context.filesDir, SNAPSHOT_FILE), MailStoreCodec.encodeSnapshot(snapshot))
    }

    fun loadReadState(context: Context): MailReadState = synchronized(lock) {
        val file = File(context.filesDir, READ_STATE_FILE)
        if (!file.isFile) return MailReadState.EMPTY
        MailStoreCodec.decodeReadState(runCatching { file.readText(Charsets.UTF_8) }.getOrNull().orEmpty())
    }

    fun saveReadState(context: Context, state: MailReadState) = synchronized(lock) {
        writeAtomic(File(context.filesDir, READ_STATE_FILE), MailStoreCodec.encodeReadState(state))
    }

    fun updateReadState(context: Context, transform: (MailReadState) -> MailReadState): MailReadState =
        synchronized(lock) {
            val current = loadReadState(context)
            val next = transform(current)
            if (next != current) {
                writeAtomic(File(context.filesDir, READ_STATE_FILE), MailStoreCodec.encodeReadState(next))
            }
            next
        }

    fun hasBody(context: Context, messageId: String): Boolean = synchronized(lock) {
        bodyFile(context, messageId).isFile
    }

    fun loadBody(context: Context, messageId: String): MailBody? = synchronized(lock) {
        val file = bodyFile(context, messageId)
        if (!file.isFile) return null
        MailStoreCodec.decodeBody(runCatching { file.readText(Charsets.UTF_8) }.getOrNull().orEmpty())
    }

    fun saveBody(context: Context, messageId: String, body: MailBody) = synchronized(lock) {
        val dir = File(context.filesDir, BODIES_DIR).apply { mkdirs() }
        writeAtomic(File(dir, "${MailPolicy.messageFileKey(messageId)}.json"), MailStoreCodec.encodeBody(body))
    }

    fun markMessageBodyCached(context: Context, messageId: String) = synchronized(lock) {
        val snap = loadSnapshot(context)
        val idx = snap.messages.indexOfFirst { it.id == messageId }
        if (idx >= 0 && !snap.messages[idx].hasCachedBody) {
            val updated = snap.messages.toMutableList()
            updated[idx] = updated[idx].copy(hasCachedBody = true)
            saveSnapshot(context, snap.copy(messages = updated))
        }
    }

    fun loadAttachmentList(context: Context, messageId: String): List<MailAttachmentMeta>? = synchronized(lock) {
        val file = File(File(context.filesDir, ATTACHMENTS_META_DIR), "${MailPolicy.messageFileKey(messageId)}.json")
        if (!file.isFile) return null
        MailStoreCodec.decodeAttachments(runCatching { file.readText(Charsets.UTF_8) }.getOrNull().orEmpty())
    }

    fun saveAttachmentList(context: Context, messageId: String, items: List<MailAttachmentMeta>) = synchronized(lock) {
        val dir = File(context.filesDir, ATTACHMENTS_META_DIR).apply { mkdirs() }
        writeAtomic(File(dir, "${MailPolicy.messageFileKey(messageId)}.json"), MailStoreCodec.encodeAttachments(items))
    }

    fun cachedAttachmentFile(context: Context, messageId: String, attachmentId: String, name: String): File {
        val dir = File(File(context.cacheDir, ATTACHMENTS_CACHE_DIR), MailPolicy.messageFileKey(messageId)).apply {
            mkdirs()
        }
        val prefix = MailPolicy.messageFileKey(attachmentId).take(10)
        val safeName = MailPolicy.sanitizeFilename(name)
        return File(dir, "${prefix}_$safeName")
    }

    fun loadConversationThread(context: Context, conversationId: String): List<CachedMailMessage> = synchronized(lock) {
        if (conversationId.isBlank()) return emptyList()
        val file = File(File(context.filesDir, THREADS_DIR), "${MailPolicy.messageFileKey(conversationId)}.json")
        if (!file.isFile) return emptyList()
        MailStoreCodec.decodeMessageList(runCatching { file.readText(Charsets.UTF_8) }.getOrNull().orEmpty())
    }

    fun saveConversationThread(context: Context, conversationId: String, messages: List<CachedMailMessage>) =
        synchronized(lock) {
            if (conversationId.isBlank()) return
            val dir = File(context.filesDir, THREADS_DIR).apply { mkdirs() }
            writeAtomic(
                File(dir, "${MailPolicy.messageFileKey(conversationId)}.json"),
                MailStoreCodec.encodeMessageList(messages),
            )
        }

    fun loadFolderDirectory(context: Context): Map<String, String> = synchronized(lock) {
        val file = File(context.filesDir, FOLDER_DIR_FILE)
        if (!file.isFile) return emptyMap()
        MailStoreCodec.decodeFolderDirectory(runCatching { file.readText(Charsets.UTF_8) }.getOrNull().orEmpty())
    }

    fun saveFolderDirectory(context: Context, map: Map<String, String>) = synchronized(lock) {
        if (map.isEmpty()) return
        writeAtomic(File(context.filesDir, FOLDER_DIR_FILE), MailStoreCodec.encodeFolderDirectory(map))
    }

    /** 删除不再存在于缓存快照及活跃跨文件夹对话中的邮件正文与附件元数据，释放空间。 */
    fun pruneOrphanedBodies(
        context: Context,
        validMessageIds: Set<String>,
        validConversationIds: Set<String> = emptySet(),
    ) = synchronized(lock) {
        val validKeys = validMessageIds.mapTo(HashSet()) { MailPolicy.messageFileKey(it) }
        val threadsDir = File(context.filesDir, THREADS_DIR)
        if (threadsDir.isDirectory) {
            val validConvKeys = validConversationIds.mapTo(HashSet()) { MailPolicy.messageFileKey(it) }
            threadsDir.listFiles()?.forEach { file ->
                val base = file.nameWithoutExtension
                if (validConvKeys.isNotEmpty() && base !in validConvKeys) {
                    file.delete()
                } else {
                    val cached = MailStoreCodec.decodeMessageList(
                        runCatching { file.readText(Charsets.UTF_8) }.getOrNull().orEmpty(),
                    )
                    for (m in cached) validKeys += MailPolicy.messageFileKey(m.id)
                }
            }
        }
        for (dirName in listOf(BODIES_DIR, ATTACHMENTS_META_DIR)) {
            val dir = File(context.filesDir, dirName)
            if (!dir.isDirectory) continue
            dir.listFiles()?.forEach { file ->
                val base = file.nameWithoutExtension
                if (base !in validKeys) file.delete()
            }
        }
        val attCacheDir = File(context.cacheDir, ATTACHMENTS_CACHE_DIR)
        if (attCacheDir.isDirectory) {
            attCacheDir.listFiles()?.forEach { sub ->
                if (sub.name !in validKeys) sub.deleteRecursively()
            }
        }
    }

    fun clearAll(context: Context) = synchronized(lock) {
        File(context.filesDir, SNAPSHOT_FILE).delete()
        File(context.filesDir, READ_STATE_FILE).delete()
        File(context.filesDir, FOLDER_DIR_FILE).delete()
        File(context.filesDir, BODIES_DIR).deleteRecursively()
        File(context.filesDir, THREADS_DIR).deleteRecursively()
        File(context.filesDir, ATTACHMENTS_META_DIR).deleteRecursively()
        File(context.cacheDir, ATTACHMENTS_CACHE_DIR).deleteRecursively()
    }

    private fun bodyFile(context: Context, messageId: String): File =
        File(File(context.filesDir, BODIES_DIR), "${MailPolicy.messageFileKey(messageId)}.json")

    private fun writeAtomic(target: File, content: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(content, Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.writeText(content, Charsets.UTF_8)
            tmp.delete()
        }
    }
}
