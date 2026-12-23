package com.maxyuan.outlookcalsync

import android.content.Intent
import android.os.Bundle
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.core.view.isVisible
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.Locale
import kotlin.concurrent.thread

/**
 * Outlook 风格对话阅读器：
 * - 轻量平铺连续对话流，按时间正序叠放，长对话自动折叠中间多封历史为堆叠条；
 * - 自动跨文件夹补全同一 conversationId 的往来邮件（含「已发送」回复），并优先使用 Exchange uniqueBody 折叠引用历史；
 * - 禁 JS 沙盒渲染，支持按需加载远程图片、内联 cid 图片及每封邮件独立附件下载。
 */
class MailDetailActivity : MailScreen() {
    private lateinit var store: SecureStore
    private lateinit var folderLabelView: TextView
    private lateinit var surfaceToggleBtn: ImageButton
    private lateinit var expandAllBtn: ImageButton
    private lateinit var readToggleBtn: ImageButton
    private lateinit var refreshBtn: ImageButton
    private lateinit var htmlBanner: LinearLayout
    private lateinit var webView: WebView

    private var sessionToken: Int = 0
    private var baseFolderLabel: String = "Outlook Mail"
    private var useThreadMode: Boolean = true
    private var conversationId: String = ""
    private var localThreadMessages: List<CachedMailMessage> = emptyList()
    private var threadMessages: List<CachedMailMessage> = emptyList()
    private var targetMessageId: String = ""
    private var initiallyExpandedIds: Set<String> = emptySet()
    private var expandAllOverride: Boolean? = null
    private var syncingThread: Boolean = false
    private var bodiesById = HashMap<String, MailBody>()
    private var attachmentsById = HashMap<String, List<MailAttachmentMeta>>()
    private var cidMapsById = HashMap<String, Map<String, String>>()
    private var allowRemoteImages: Boolean = false
    private var darkHtmlBody: Boolean = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = SecureStore(this)
        darkHtmlBody = store.mailDarkHtmlBody
        buildUi()
        loadIntentConversation(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) {
            setIntent(intent)
            loadIntentConversation(intent)
        }
    }

    override fun onDestroy() {
        (webView.parent as? ViewGroup)?.removeView(webView)
        webView.stopLoading()
        webView.destroy()
        super.onDestroy()
    }

    private fun buildUi() {
        val root = column()
        val toolbar = row().apply {
            pad(4, 4)
            addView(action(R.drawable.mail_back, "返回") { finish() })
            folderLabelView = label("", 16f, ink, true)
            addView(folderLabelView, fillWidth())
            surfaceToggleBtn = action(R.drawable.mail_light, "切换正文底色") { toggleHtmlSurface() }
            expandAllBtn = action(R.drawable.mail_expand, "展开对话") { toggleExpandAll() }
            readToggleBtn = action(R.drawable.mail_unread, "标为未读") { toggleLocalRead() }
            refreshBtn = action(R.drawable.mail_refresh, "刷新邮件") { loadThreadExtrasAsync(forceRefresh = true) }
            addView(surfaceToggleBtn)
            addView(expandAllBtn)
            addView(readToggleBtn)
            addView(refreshBtn)
        }
        root.addView(toolbar)
        root.addView(line())
        htmlBanner = row().apply {
            setBackgroundColor(wash)
            setPadding(dp(16), 0, dp(6), 0)
            addView(symbol(R.drawable.mail_shield, secondary, 18))
            addView(label("已拦截远程图片", 13f, secondary).apply {
                maxLines = 2
                pad(8, 4)
            }, fillWidth())
            addView(label("显示图片", 14f, accent, true).apply {
                minimumHeight = dp(48)
                gravity = android.view.Gravity.CENTER
                pad(12, 0)
                background = ripple(radius = 12)
                isFocusable = true
                setOnClickListener {
                    allowRemoteImages = true
                    renderConversation()
                }
            })
            visibility = View.GONE
        }
        root.addView(htmlBanner)
        webView = WebView(this).apply { setBackgroundColor(paper) }
        configureWebView(webView)
        root.addView(webView, fillHeight())
        showScreen(root)
    }

    private fun loadIntentConversation(intent: Intent?) {
        val msgId = intent?.getStringExtra(EXTRA_MESSAGE_ID).orEmpty()
        val snap = MailStore.loadSnapshot(applicationContext)
        val found = snap.messages.firstOrNull { it.id == msgId }
        if (found == null) {
            toast("邮件已不在本地缓存中")
            finish()
            return
        }
        val useThread = intent?.getBooleanExtra(EXTRA_THREAD_MODE, store.mailGroupByConversation)
            ?: store.mailGroupByConversation
        val selectedFolderIds = store.selectedMailFolderIds
        val pool = if (selectedFolderIds.isEmpty()) snap.messages else snap.messages.filter { it.folderId in selectedFolderIds }
        val priorReadState = MailStore.loadReadState(applicationContext)

        sessionToken++
        useThreadMode = useThread
        conversationId = found.conversationId
        localThreadMessages = if (useThread) MailPolicy.threadMessagesFor(pool, found) else listOf(found)
        val cachedCrossFolder = if (useThread && conversationId.isNotBlank()) {
            val dirMap = MailStore.loadFolderDirectory(applicationContext)
            val sentId = store.mailSentFolderId
            MailStore.loadConversationThread(applicationContext, conversationId).map { m ->
                if (m.folderPath == "其他文件夹" || m.folderPath.isBlank()) {
                    val resolved = dirMap[m.folderId] ?: if (sentId.isNotEmpty() && m.folderId == sentId) "已发送" else m.folderPath
                    m.copy(folderPath = resolved)
                } else {
                    m
                }
            }
        } else {
            emptyList()
        }
        threadMessages = MailPolicy.mergeThreadMessages(localThreadMessages, cachedCrossFolder)
        targetMessageId = found.id
        // Outlook 风格：所有未读邮件 + 点击定位邮件 + 最新一封默认展开，历史已读默认折叠
        initiallyExpandedIds = threadMessages
            .filter { !MailPolicy.isEffectivelyRead(it, priorReadState) }
            .mapTo(HashSet()) { it.id } + found.id + threadMessages.last().id
        expandAllOverride = null
        syncingThread = useThread && conversationId.isNotBlank()
        allowRemoteImages = false
        bodiesById.clear()
        attachmentsById.clear()
        cidMapsById.clear()

        // 打开即在本地将已选目录内的该对话邮件标为已读
        val nextState = MailStore.updateReadState(applicationContext) {
            MailPolicy.markRead(it, localThreadMessages.map { m -> m.id })
        }
        store.mailReadStateUpdatedAt = System.currentTimeMillis()
        if (MailPolicy.unreadCount(pool, nextState) == 0) {
            MailNotifier.clear(applicationContext)
        }

        // 先加载本地已有缓存的正文和附件元数据（含上次跨文件夹缓存），瞬间首屏渲染
        for (m in threadMessages) {
            MailStore.loadBody(applicationContext, m.id)?.let { bodiesById[m.id] = it }
            MailStore.loadAttachmentList(applicationContext, m.id)?.let { attachmentsById[m.id] = it }
        }

        baseFolderLabel = found.folderPath.substringAfterLast(" / ").ifBlank { "Outlook Mail" }
        updateToolbarButtons()
        renderConversation()
        loadThreadExtrasAsync(forceRefresh = false)
    }

    private fun updateToolbarButtons() {
        fun ImageButton.describe(icon: Int, label: String) {
            setImageResource(icon)
            contentDescription = label
            tooltipText = label
        }
        folderLabelView.text = if (syncingThread) "同步中…" else baseFolderLabel
        refreshBtn.isEnabled = !syncingThread
        refreshBtn.alpha = if (syncingThread) .4f else 1f
        surfaceToggleBtn.isVisible = night && MailConversationRenderer.hasAnyHtmlBody(threadMessages, bodiesById)
        if (darkHtmlBody) surfaceToggleBtn.describe(R.drawable.mail_light, "使用浅色正文")
        else surfaceToggleBtn.describe(R.drawable.mail_dark, "使用深色正文")
        expandAllBtn.isVisible = threadMessages.size > 1
        if (expandAllOverride == true) expandAllBtn.describe(R.drawable.mail_collapse, "收起历史邮件")
        else expandAllBtn.describe(R.drawable.mail_expand, "展开全部邮件")

        val state = MailStore.loadReadState(applicationContext)
        val allRead = localThreadMessages.ifEmpty { threadMessages }.all { MailPolicy.isEffectivelyRead(it, state) }
        if (allRead) readToggleBtn.describe(R.drawable.mail_unread, "在本机标为未读")
        else readToggleBtn.describe(R.drawable.mail_read, "在本机标为已读")
        readToggleBtn.setColorFilter(if (allRead) ink else accent)
    }

    private fun toggleHtmlSurface() {
        darkHtmlBody = !darkHtmlBody
        store.mailDarkHtmlBody = darkHtmlBody
        updateToolbarButtons()
        renderConversation()
    }

    private fun toggleExpandAll() {
        expandAllOverride = if (expandAllOverride == true) false else true
        updateToolbarButtons()
        renderConversation()
    }

    private fun toggleLocalRead() {
        val tracked = localThreadMessages.ifEmpty { threadMessages }
        if (tracked.isEmpty()) return
        val state = MailStore.loadReadState(applicationContext)
        val allRead = tracked.all { MailPolicy.isEffectivelyRead(it, state) }
        MailStore.updateReadState(applicationContext) { cur ->
            if (allRead) MailPolicy.markUnread(cur, listOf(tracked.last().id))
            else MailPolicy.markRead(cur, tracked.map { it.id })
        }
        store.mailReadStateUpdatedAt = System.currentTimeMillis()
        updateToolbarButtons()
        toast(if (allRead) "已在本地标为未读" else "已在本地标为已读")
    }

    private fun renderConversation() {
        htmlBanner.isVisible = !allowRemoteImages && MailConversationRenderer.hasAnyRemoteImages(threadMessages, bodiesById)
        val html = MailConversationRenderer.renderConversationHtml(
            ConversationRenderInput(
                messages = threadMessages,
                bodiesById = bodiesById,
                attachmentsById = attachmentsById,
                cidMapsById = cidMapsById,
                initiallyExpandedIds = initiallyExpandedIds,
                targetMessageId = targetMessageId,
                expandAllOverride = expandAllOverride,
                isNightTheme = night,
                darkHtmlBody = darkHtmlBody,
                sentFolderId = store.mailSentFolderId,
            ),
        )
        webView.settings.blockNetworkLoads = !allowRemoteImages
        webView.loadDataWithBaseURL("https://outlook.local/", html, "text/html", "UTF-8", null)
    }

    /** 后台跨文件夹补全完整对话（含「已发送」回复与 uniqueBody），并补齐正文、附件列表与内联 cid 图片。 */
    private fun loadThreadExtrasAsync(forceRefresh: Boolean) {
        val currentToken = sessionToken
        val initialMsgs = threadMessages.toList()
        val localMsgs = localThreadMessages.toList()
        val threadCid = conversationId
        val shouldFetchCrossFolder = useThreadMode && threadCid.isNotBlank()
        val targetId = targetMessageId
        val existingBodiesSnapshot = HashMap(bodiesById)
        val existingAttsSnapshot = HashMap(attachmentsById)
        val existingCidsSnapshot = HashMap(cidMapsById)
        if (initialMsgs.isEmpty()) return
        if (forceRefresh) {
            syncingThread = shouldFetchCrossFolder
            updateToolbarButtons()
            toast("正在刷新完整对话…")
        }

        val app = applicationContext
        thread(name = "load-thread-extras") {
            val needBodiesInitial = initialMsgs.filter { forceRefresh || it.id !in existingBodiesSnapshot }
            val needAttsInitial = initialMsgs.filter { m ->
                val b = existingBodiesSnapshot[m.id]
                val mayHaveCid = b?.contentType == "html" && b.content.contains("cid:", ignoreCase = true)
                (m.hasAttachments || mayHaveCid) && (forceRefresh || m.id !in existingAttsSnapshot)
            }
            val needInlineInitial = initialMsgs.filter { m ->
                val b = existingBodiesSnapshot[m.id]
                b?.contentType == "html" && b.content.contains("cid:", ignoreCase = true) && m.id !in existingCidsSnapshot
            }
            if (!shouldFetchCrossFolder && needBodiesInitial.isEmpty() && needAttsInitial.isEmpty() && needInlineInitial.isEmpty()) {
                return@thread
            }

            var anyUpdated = false
            var mergedThread: List<CachedMailMessage>? = null
            val newBodies = HashMap<String, MailBody>()
            val newAtts = HashMap<String, List<MailAttachmentMeta>>()
            val newCids = HashMap<String, Map<String, String>>()

            val outcome = runCatching {
                runBlocking {
                    SyncWorker.withSyncLock {
                        val s = SecureStore(app)
                        val client = GraphClient(s)
                        var token = client.accessToken(GraphClient.MAIL_SCOPE)
                        var retried = false

                        fun <T> withRetry(call: (String) -> T): T = try {
                            call(token)
                        } catch (e: GraphException) {
                            if (e.statusCode == 401 && !retried) {
                                retried = true
                                GraphClient.clearTokenCache()
                                token = client.accessToken(GraphClient.MAIL_SCOPE, forceRefresh = true)
                                call(token)
                            } else {
                                throw e
                            }
                        }

                        var activeMsgs = initialMsgs

                        // 1. 跨文件夹补全完整对话（含 Sent Items 回复与 Exchange uniqueBody）
                        if (shouldFetchCrossFolder) {
                            var sentId = s.mailSentFolderId
                            if (sentId.isEmpty()) {
                                sentId = runCatching { withRetry { t -> client.fetchWellKnownFolder(t, "sentitems")?.first } }
                                    .getOrNull().orEmpty()
                                if (sentId.isNotEmpty()) s.mailSentFolderId = sentId
                            }
                            var deletedId = s.mailDeletedFolderId
                            if (deletedId.isEmpty()) {
                                deletedId = runCatching { withRetry { t -> client.fetchWellKnownFolder(t, "deleteditems")?.first } }
                                    .getOrNull().orEmpty()
                                if (deletedId.isNotEmpty()) s.mailDeletedFolderId = deletedId
                            }

                            val folderLabels = HashMap(MailStore.loadFolderDirectory(app))
                            for (f in s.selectedMailFolders) {
                                folderLabels[f.id] = f.fullPath.ifBlank { f.displayName }
                            }
                            if (sentId.isNotEmpty()) folderLabels[sentId] = "已发送"

                            val remoteFetched = withRetry { t ->
                                client.fetchConversationMessages(
                                    token = t,
                                    conversationId = threadCid,
                                    folderLabelsById = folderLabels,
                                    deletedItemsFolderId = deletedId,
                                    sentItemsFolderId = sentId,
                                    preferredFolderIds = s.selectedMailFolderIds,
                                    preserveMessageId = targetId,
                                )
                            }
                            val remoteCached = ArrayList<CachedMailMessage>(remoteFetched.size)
                            for (rm in remoteFetched) {
                                val b = rm.body
                                if (b != null) {
                                    val prevBody = existingBodiesSnapshot[rm.id]
                                    if (forceRefresh || prevBody != b) {
                                        MailStore.saveBody(app, rm.id, b)
                                        MailStore.markMessageBodyCached(app, rm.id)
                                        newBodies[rm.id] = b
                                        anyUpdated = true
                                    }
                                }
                                remoteCached += MailPolicy.toCached(
                                    rm,
                                    hasCachedBody = b != null || MailStore.hasBody(app, rm.id),
                                )
                            }
                            val merged = MailPolicy.mergeThreadMessages(localMsgs, remoteCached)
                            MailStore.saveConversationThread(app, threadCid, merged)
                            mergedThread = merged
                            activeMsgs = merged
                            if (merged != initialMsgs) anyUpdated = true
                        }

                        // 2. 补齐尚未获取的正文（如单封模式或跨文件夹接口未命中的项）
                        val needBodies = activeMsgs.filter { m ->
                            m.id !in newBodies && (forceRefresh || m.id !in existingBodiesSnapshot)
                        }
                        for (m in needBodies) {
                            val body = runCatching { withRetry { t -> client.fetchMessageBody(t, m.id) } }.getOrNull()
                            if (body != null) {
                                MailStore.saveBody(app, m.id, body)
                                MailStore.markMessageBodyCached(app, m.id)
                                newBodies[m.id] = body
                                anyUpdated = true
                            }
                        }

                        // 3. 补齐每封邮件的附件列表（含跨文件夹新补入的邮件）
                        val attTargets = activeMsgs.filter { m ->
                            val b = newBodies[m.id] ?: existingBodiesSnapshot[m.id] ?: MailStore.loadBody(app, m.id)
                            val hasCid = b?.contentType == "html" && b.content.contains("cid:", ignoreCase = true)
                            val cachedAtt = existingAttsSnapshot[m.id] ?: MailStore.loadAttachmentList(app, m.id)?.also {
                                newAtts[m.id] = it
                            }
                            (m.hasAttachments || hasCid) && (forceRefresh || cachedAtt == null)
                        }
                        for (m in attTargets) {
                            val list = runCatching { withRetry { t -> client.fetchMessageAttachments(t, m.id) } }.getOrNull()
                            if (list != null) {
                                MailStore.saveAttachmentList(app, m.id, list)
                                newAtts[m.id] = list
                                anyUpdated = true
                            }
                        }

                        // 4. 解析每封 HTML 邮件的内联 cid 图片
                        for (m in activeMsgs) {
                            val b = newBodies[m.id] ?: existingBodiesSnapshot[m.id] ?: continue
                            if (b.contentType != "html" || !b.content.contains("cid:", ignoreCase = true)) continue
                            val atts = newAtts[m.id] ?: existingAttsSnapshot[m.id] ?: continue
                            val inlineTargets = atts
                                .filter { it.isInline && it.contentId.isNotEmpty() && it.size in 1L..MAX_INLINE_BYTES }
                                .take(MAX_INLINE_IMAGES)
                            if (inlineTargets.isEmpty()) continue
                            val cidMap = HashMap<String, String>()
                            for (att in inlineTargets) {
                                val cached = MailStore.cachedAttachmentFile(app, m.id, att.id, att.name)
                                val bytes = if (cached.isFile && cached.length() > 0L) {
                                    runCatching { cached.readBytes() }.getOrNull()
                                } else {
                                    runCatching {
                                        val downloaded = withRetry { t -> client.downloadAttachmentBytes(t, m.id, att.id) }
                                        cached.parentFile?.mkdirs()
                                        cached.writeBytes(downloaded)
                                        downloaded
                                    }.getOrNull()
                                }
                                if (bytes != null && bytes.isNotEmpty()) {
                                    val mime = att.contentType.ifBlank { "image/png" }
                                    cidMap[att.contentId] = "data:$mime;base64,${Base64.encodeToString(bytes, Base64.NO_WRAP)}"
                                }
                            }
                            if (cidMap.isNotEmpty()) {
                                newCids[m.id] = cidMap
                                anyUpdated = true
                            }
                        }
                    }
                }
            }

            runOnUiThread {
                if (isFinishing || isDestroyed || sessionToken != currentToken) return@runOnUiThread
                syncingThread = false
                if (outcome.isFailure && forceRefresh) {
                    toast("刷新失败: ${outcome.exceptionOrNull()?.message}")
                }
                if (mergedThread != null) {
                    val prevLastId = threadMessages.lastOrNull()?.id
                    threadMessages = mergedThread!!
                    val newLastId = threadMessages.lastOrNull()?.id
                    if (newLastId != null && newLastId != prevLastId) {
                        initiallyExpandedIds = initiallyExpandedIds + newLastId
                    }
                    for (m in threadMessages) {
                        if (m.id !in bodiesById && m.id !in newBodies) {
                            MailStore.loadBody(applicationContext, m.id)?.let { bodiesById[m.id] = it }
                        }
                        if (m.id !in attachmentsById && m.id !in newAtts) {
                            MailStore.loadAttachmentList(applicationContext, m.id)?.let { attachmentsById[m.id] = it }
                        }
                    }
                }
                if (anyUpdated) {
                    bodiesById.putAll(newBodies)
                    attachmentsById.putAll(newAtts)
                    cidMapsById.putAll(newCids)
                }
                updateToolbarButtons()
                if (anyUpdated) {
                    renderConversation()
                }
            }
        }
    }

    private fun configureWebView(wv: WebView) {
        wv.settings.apply {
            javaScriptEnabled = false
            domStorageEnabled = false
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            useWideViewPort = false
            loadWithOverviewMode = false
            textZoom = (resources.configuration.fontScale * 100).toInt().coerceAtLeast(85)
            builtInZoomControls = true
            displayZoomControls = false
            blockNetworkLoads = true
        }
        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return true
                val scheme = uri.scheme?.lowercase(Locale.ROOT)
                when (scheme) {
                    "outlook-att" -> {
                        val msgIdx = uri.host?.toIntOrNull()
                        val attIdx = uri.pathSegments?.firstOrNull()?.toIntOrNull()
                        if (msgIdx != null && attIdx != null) {
                            val msg = threadMessages.getOrNull(msgIdx)
                            val att = msg?.let { attachmentsById[it.id]?.filter { a -> !a.isInline }?.getOrNull(attIdx) }
                            if (msg != null && att != null) openAttachment(msg, att)
                        }
                    }
                    "outlook-web" -> {
                        val msgIdx = uri.host?.toIntOrNull()
                        val link = msgIdx?.let { threadMessages.getOrNull(it)?.webLink }.orEmpty()
                        if (link.isNotBlank()) {
                            runCatching { startActivity(Intent(Intent.ACTION_VIEW, link.toUri())) }
                                .onFailure { toast("无法打开网页链接") }
                        }
                    }
                    "http", "https", "mailto", "tel" -> {
                        runCatching { startActivity(Intent(Intent.ACTION_VIEW, uri)) }
                            .onFailure { toast("无法打开链接") }
                    }
                }
                return true
            }
        }
    }

    private fun openAttachment(msg: CachedMailMessage, att: MailAttachmentMeta) {
        val app = applicationContext
        val cachedFile = MailStore.cachedAttachmentFile(app, msg.id, att.id, att.name)
        if (cachedFile.isFile && cachedFile.length() > 0L) {
            launchAttachmentViewer(cachedFile, att.contentType)
            return
        }
        toast("正在下载 ${att.name}…")
        thread(name = "download-mail-attachment") {
            val result = runCatching {
                val bytes = runBlocking {
                    SyncWorker.withSyncLock {
                        val s = SecureStore(app)
                        val client = GraphClient(s)
                        val token = client.accessToken(GraphClient.MAIL_SCOPE)
                        try {
                            client.downloadAttachmentBytes(token, msg.id, att.id)
                        } catch (e: GraphException) {
                            if (e.statusCode == 401) {
                                GraphClient.clearTokenCache()
                                client.downloadAttachmentBytes(
                                    client.accessToken(GraphClient.MAIL_SCOPE, forceRefresh = true),
                                    msg.id,
                                    att.id,
                                )
                            } else {
                                throw e
                            }
                        }
                    }
                }
                cachedFile.parentFile?.mkdirs()
                cachedFile.writeBytes(bytes)
                cachedFile
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.onSuccess { file -> launchAttachmentViewer(file, att.contentType) }
                result.onFailure { err -> toast("下载附件失败: ${err.message}") }
            }
        }
    }

    private fun launchAttachmentViewer(file: File, contentType: String) {
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        val mime = contentType.ifBlank { "*/*" }
        val viewIntent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (runCatching { startActivity(viewIntent) }.isSuccess) return
        val shareIntent = Intent(Intent.ACTION_SEND)
            .setType(mime)
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { startActivity(Intent.createChooser(shareIntent, "打开附件")) }
            .onFailure { toast("未找到可打开此附件的应用") }
    }


    companion object {
        const val EXTRA_MESSAGE_ID = "mail_message_id"
        const val EXTRA_THREAD_MODE = "mail_thread_mode"
        private const val MAX_INLINE_BYTES = 2 * 1024 * 1024L
        private const val MAX_INLINE_IMAGES = 10
    }
}
