package com.maxyuan.outlookcalsync

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs

/** 独立桌面入口「Outlook Mail」：仅展示所选文件夹的本地缓存邮件，支持本地已读/未读管理。 */
class MailActivity : Activity() {
    private lateinit var store: SecureStore
    private lateinit var palette: UiPalette
    private lateinit var unreadBadgeView: TextView
    private lateinit var syncHintView: TextView
    private lateinit var threadToggleBtn: TextView
    private lateinit var unreadToggleBtn: TextView
    private lateinit var markAllReadBtn: TextView
    private lateinit var searchToggleBtn: TextView
    private lateinit var folderStripScroll: HorizontalScrollView
    private lateinit var folderStrip: LinearLayout
    private lateinit var searchBarWrap: LinearLayout
    private lateinit var searchInput: EditText
    private lateinit var listScroll: ScrollView
    private lateinit var listContainer: LinearLayout

    private var snapshot: MailSnapshot = MailSnapshot.EMPTY
    private var readState: MailReadState = MailReadState.EMPTY
    private var selectedFolderId: String? = null
    private var groupByConversation: Boolean = true
    private var unreadOnly: Boolean = false
    private var searchExpanded: Boolean = false
    private var searchQuery: String = ""

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key in setOf("mailCacheUpdatedAt", "mailReadStateUpdatedAt", "lastMailResult", "mailSelectedFolders")) {
            runOnUiThread { reloadAndRender() }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = SecureStore(this)
        groupByConversation = store.mailGroupByConversation
        palette = UiPalette.from(this)
        buildUi()
        reloadAndRender()
    }

    override fun onResume() {
        super.onResume()
        store.listen(prefsListener)
        reloadAndRender()
    }

    override fun onPause() {
        store.unlisten(prefsListener)
        super.onPause()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(palette.bg)
        }

        // Row 1: Title + Unread Badge + Refresh / Folders / Settings
        val headerRow1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(14), dp(4))
        }
        val titleWrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleWrap.addView(TextView(this).apply {
            text = "Outlook Mail"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(palette.textPrimary)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        unreadBadgeView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(null, Typeface.BOLD)
            maxLines = 1
            isSingleLine = true
            setPadding(dp(7), dp(2), dp(7), dp(2))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { leftMargin = dp(6); rightMargin = dp(6) }
        }
        titleWrap.addView(unreadBadgeView)

        val refreshBtn = pillButton("刷新", palette.chipBg, palette.textPrimary) { triggerMailRefresh() }
        val foldersBtn = pillButton("目录", palette.chipBg, palette.textPrimary) { openFolderPicker() }
        val settingsBtn = pillButton("⚙", palette.chipBg, palette.textSecondary) {
            startActivity(Intent(this, MainActivity::class.java))
        }
        headerRow1.addView(titleWrap)
        headerRow1.addView(refreshBtn)
        headerRow1.addView(spacer(dp(5)))
        headerRow1.addView(foldersBtn)
        headerRow1.addView(spacer(dp(5)))
        headerRow1.addView(settingsBtn)
        root.addView(headerRow1)

        // Row 2: Sync status line
        syncHintView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(palette.textMuted)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(18), dp(2), dp(16), dp(4))
        }
        root.addView(syncHintView)

        // Row 3: Quick action pills (Thread / Unread / Mark all read / Search)
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(2), dp(14), dp(6))
        }
        threadToggleBtn = pillButton("按对话", palette.chipBg, palette.textPrimary) {
            groupByConversation = !groupByConversation
            store.mailGroupByConversation = groupByConversation
            renderAll()
        }
        unreadToggleBtn = pillButton("仅未读", palette.chipBg, palette.textPrimary) {
            unreadOnly = !unreadOnly
            renderAll()
        }
        markAllReadBtn = pillButton("全部已读", palette.chipBg, palette.textPrimary) {
            markVisibleAllRead()
        }
        searchToggleBtn = pillButton("搜索", palette.chipBg, palette.textPrimary) {
            searchExpanded = !searchExpanded
            if (!searchExpanded && searchQuery.isNotEmpty()) {
                searchInput.setText("")
            }
            renderAll()
        }
        actionRow.addView(threadToggleBtn)
        actionRow.addView(spacer(dp(6)))
        actionRow.addView(unreadToggleBtn)
        actionRow.addView(spacer(dp(6)))
        actionRow.addView(markAllReadBtn)
        actionRow.addView(spacer(dp(6)))
        actionRow.addView(searchToggleBtn)
        root.addView(actionRow)

        // Folder filter pills
        folderStrip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(16), dp(2), dp(16), dp(8))
        }
        folderStripScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(folderStrip)
        }
        root.addView(folderStripScroll)

        // Collapsible search bar
        searchBarWrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), 0, dp(16), dp(8))
            visibility = View.GONE
        }
        val searchBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedRect(palette.cardBg, dp(12).toFloat(), palette.divider, dp(1))
            setPadding(dp(12), dp(4), dp(8), dp(4))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        searchInput = EditText(this).apply {
            hint = "搜主题 / 发件人 / 摘要…"
            setHintTextColor(palette.textMuted)
            setTextColor(palette.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            background = null
            setSingleLine()
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    searchQuery = s?.toString().orEmpty()
                    renderMessageList()
                }
            })
        }
        val clearSearchBtn = TextView(this).apply {
            text = "✕"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(palette.textMuted)
            setPadding(dp(8), dp(4), dp(6), dp(4))
            setOnClickListener { searchInput.setText("") }
        }
        searchBox.addView(searchInput)
        searchBox.addView(clearSearchBtn)
        searchBarWrap.addView(searchBox)
        root.addView(searchBarWrap)

        // Message list
        listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(2), dp(12), dp(24))
        }
        listScroll = ScrollView(this).apply {
            isFillViewport = true
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            addView(listContainer)
        }
        root.addView(listScroll)

        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
    }

    private fun reloadAndRender() {
        snapshot = MailStore.loadSnapshot(applicationContext)
        readState = MailStore.loadReadState(applicationContext)
        val validFolderIds = activeFolders().mapTo(HashSet()) { it.id }
        if (selectedFolderId != null && selectedFolderId !in validFolderIds) {
            selectedFolderId = null
        }
        renderAll()
    }

    private fun activeFolders(): List<CachedMailFolder> {
        val selected = store.selectedMailFolders
        return if (selected.isNotEmpty()) selected else snapshot.folders
    }

    private fun activeMessages(): List<CachedMailMessage> {
        val selectedIds = store.selectedMailFolderIds
        return if (selectedIds.isEmpty()) snapshot.messages else snapshot.messages.filter { it.folderId in selectedIds }
    }

    private fun renderAll() {
        val visiblePool = activeMessages()
        val totalUnread = MailPolicy.unreadCount(visiblePool, readState)
        if (totalUnread > 0) {
            unreadBadgeView.text = "$totalUnread 未读"
            unreadBadgeView.setTextColor(Color.WHITE)
            unreadBadgeView.background = roundedRect(palette.todayBlue, dp(10).toFloat())
            unreadBadgeView.visibility = View.VISIBLE
        } else {
            unreadBadgeView.text = "已全部已读"
            unreadBadgeView.setTextColor(palette.textMuted)
            unreadBadgeView.background = roundedRect(palette.chipBg, dp(10).toFloat())
            unreadBadgeView.visibility = if (visiblePool.isEmpty()) View.GONE else View.VISIBLE
        }

        val lastMail = store.lastMailResult
        syncHintView.text = when {
            lastMail.contains("同步邮件中") || lastMail.contains("失败") -> lastMail
            snapshot.updatedAtMillis > 0L -> {
                val t = Instant.ofEpochMilli(snapshot.updatedAtMillis)
                    .atZone(ZoneId.systemDefault())
                    .format(DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT))
                "$t 更新 · ${activeFolders().size} 个目录 · ${visiblePool.size} 封"
            }
            activeFolders().isNotEmpty() -> "已选 ${activeFolders().size} 个目录，点右上角刷新"
            else -> "尚未选择同步文件夹"
        }

        threadToggleBtn.setTextColor(if (groupByConversation) Color.WHITE else palette.textPrimary)
        threadToggleBtn.background = roundedRect(
            if (groupByConversation) palette.todayBlue else palette.chipBg,
            dp(14).toFloat(),
        )

        unreadToggleBtn.setTextColor(if (unreadOnly) Color.WHITE else palette.textPrimary)
        unreadToggleBtn.background = roundedRect(if (unreadOnly) palette.todayBlue else palette.chipBg, dp(14).toFloat())

        searchToggleBtn.setTextColor(if (searchExpanded || searchQuery.isNotEmpty()) Color.WHITE else palette.textPrimary)
        searchToggleBtn.background = roundedRect(
            if (searchExpanded || searchQuery.isNotEmpty()) palette.todayBlue else palette.chipBg,
            dp(14).toFloat(),
        )
        searchBarWrap.visibility = if (searchExpanded) View.VISIBLE else View.GONE

        renderFolderStrip()
        renderMessageList()
    }

    private fun renderFolderStrip() {
        folderStrip.removeAllViews()
        val folders = activeFolders()
        if (folders.isEmpty()) {
            folderStripScroll.visibility = View.GONE
            return
        }
        folderStripScroll.visibility = View.VISIBLE
        val allUnread = MailPolicy.unreadCount(activeMessages(), readState)
        val allLabel = if (allUnread > 0) "全部 · $allUnread" else "全部"
        folderStrip.addView(folderChip(allLabel, selected = selectedFolderId == null) {
            selectedFolderId = null
            renderAll()
        })
        for (f in folders) {
            val unread = MailPolicy.unreadCount(activeMessages(), readState, f.id)
            val base = MailPolicy.shortFolderLabel(f, folders)
            val label = if (unread > 0) "$base · $unread" else base
            folderStrip.addView(folderChip(
                label = label,
                selected = selectedFolderId == f.id,
                onClick = {
                    selectedFolderId = f.id
                    renderAll()
                },
                onLongClick = if (folders.size > 1) ({ showFolderOrderDialog(f) }) else null,
            ))
        }
    }

    private fun showFolderOrderDialog(folder: CachedMailFolder) {
        val list = activeFolders()
        val idx = list.indexOfFirst { it.id == folder.id }
        if (idx < 0 || list.size <= 1) return

        val actions = ArrayList<Pair<String, () -> Unit>>()
        if (idx > 0) {
            actions += "移到最前" to { applyFolderReorder(MailPolicy.reorderFolders(list, folder.id, 0), folder.id) }
            actions += "向前移一位 (←)" to { applyFolderReorder(MailPolicy.moveFolderBy(list, folder.id, -1), folder.id) }
        }
        if (idx < list.lastIndex) {
            actions += "向后移一位 (→)" to { applyFolderReorder(MailPolicy.moveFolderBy(list, folder.id, +1), folder.id) }
            actions += "移到最后" to { applyFolderReorder(MailPolicy.reorderFolders(list, folder.id, list.lastIndex), folder.id) }
        }
        actions += "打开目录页完整排序…" to { openFolderPicker() }

        val label = MailPolicy.shortFolderLabel(folder, list)
        AlertDialog.Builder(this)
            .setTitle("调整「$label」顺序（第 ${idx + 1}/${list.size} 位）")
            .setItems(actions.map { it.first }.toTypedArray()) { _, which -> actions[which].second() }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun applyFolderReorder(next: List<CachedMailFolder>, movedId: String) {
        store.selectedMailFolders = next
        renderAll()
        val newPos = next.indexOfFirst { it.id == movedId }
        if (newPos >= 0) toast("已调整到第 ${newPos + 1} 位")
    }

    private fun folderChip(
        label: String,
        selected: Boolean,
        onLongClick: (() -> Unit)? = null,
        onClick: () -> Unit,
    ): TextView =
        TextView(this).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
            setTextColor(if (selected) Color.WHITE else palette.textSecondary)
            background = roundedRect(if (selected) palette.todayBlue else palette.chipBg, dp(14).toFloat())
            setPadding(dp(12), dp(6), dp(12), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { rightMargin = dp(8) }
            setOnClickListener { onClick() }
            if (onLongClick != null) {
                setOnLongClickListener {
                    onLongClick()
                    true
                }
            }
        }

    private fun renderMessageList() {
        listContainer.removeAllViews()

        val hasCreds = store.tenantId.isNotEmpty() && store.clientId.isNotEmpty() && store.refreshToken.isNotEmpty()
        if (!hasCreds) {
            listContainer.addView(emptyCard(
                title = "尚未配置 Outlook 凭据",
                subtitle = "请先在 Outlook Cal Sync 设置页填入 Tenant ID、Client ID 和 Refresh token。",
                ctaLabel = "前往配置",
            ) {
                startActivity(Intent(this, MainActivity::class.java))
            })
            return
        }

        val folders = activeFolders()
        if (folders.isEmpty()) {
            listContainer.addView(emptyCard(
                title = "选择要同步的邮件文件夹",
                subtitle = "只拉取你关心的特定文件夹（支持子文件夹），仅本机读取与标记已读。",
                ctaLabel = "选择邮件文件夹",
            ) { openFolderPicker() })
            return
        }

        val visiblePool = activeMessages()
        val showFolderTag = selectedFolderId == null && folders.size > 1
        val folderLabels = folders.associate { it.id to MailPolicy.shortFolderLabel(it, folders) }
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)

        if (groupByConversation) {
            val threads = MailPolicy.groupIntoThreads(
                messages = visiblePool,
                readState = readState,
                folderId = selectedFolderId,
                unreadOnly = unreadOnly,
                query = searchQuery,
            )
            if (threads.isEmpty()) {
                renderEmptyFilteredState(visiblePool.isEmpty())
                return
            }
            for (thread in threads) {
                listContainer.addView(buildThreadCard(thread, folderLabels, showFolderTag, today, zone))
            }
        } else {
            val filtered = MailPolicy.filterMessages(
                messages = visiblePool,
                readState = readState,
                folderId = selectedFolderId,
                unreadOnly = unreadOnly,
                query = searchQuery,
            )
            if (filtered.isEmpty()) {
                renderEmptyFilteredState(visiblePool.isEmpty())
                return
            }
            for (msg in filtered) {
                listContainer.addView(buildMessageCard(msg, folderLabels[msg.folderId], showFolderTag, today, zone))
            }
        }
    }

    private fun renderEmptyFilteredState(noCachedAtAll: Boolean) {
        if (noCachedAtAll) {
            listContainer.addView(emptyCard(
                title = "暂无已缓存的邮件",
                subtitle = "点击下方按钮立即拉取已选文件夹的最新邮件。",
                ctaLabel = "立即同步邮件",
            ) { triggerMailRefresh() })
        } else {
            listContainer.addView(emptyCard(
                title = if (unreadOnly) "没有未读邮件" else "没有匹配的邮件",
                subtitle = "可以切换目录、关闭「仅未读」或清空搜索条件查看全部邮件。",
                ctaLabel = "显示全部",
            ) {
                unreadOnly = false
                selectedFolderId = null
                searchInput.setText("")
                renderAll()
            })
        }
    }

    private fun buildThreadCard(
        thread: MailThread,
        folderLabels: Map<String, String>,
        showFolderTag: Boolean,
        today: LocalDate,
        zone: ZoneId,
    ): View {
        val latest = thread.latest
        val isRead = thread.isRead
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            background = roundedRect(
                palette.cardBg,
                dp(14).toFloat(),
                if (!isRead) palette.todayBlue else palette.divider,
                if (!isRead) dp(1) else 0,
            )
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) }
        }

        val avatarCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(dp(40), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = dp(10)
            }
        }
        val colorPair = palette.eventPalettes[abs(latest.fromName.hashCode()) % palette.eventPalettes.size]
        val initial = latest.fromName.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?"
        val avatar = TextView(this).apply {
            text = initial
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(colorPair.text)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(colorPair.fill)
            }
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
        }
        avatarCol.addView(avatar)
        if (!isRead) {
            avatarCol.addView(View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(palette.todayBlue)
                }
                layoutParams = LinearLayout.LayoutParams(dp(7), dp(7)).apply { topMargin = dp(6) }
            })
        }
        card.addView(avatarCol)

        val bodyCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val senderTv = TextView(this).apply {
            text = MailPolicy.participantsLabel(thread)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            setTypeface(null, if (!isRead) Typeface.BOLD else Typeface.NORMAL)
            setTextColor(if (!isRead) palette.textPrimary else palette.textSecondary)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        topRow.addView(senderTv)

        if (thread.messages.size > 1) {
            val badgeText = if (thread.unreadCount > 0 && thread.unreadCount < thread.messages.size) {
                "${thread.unreadCount}/${thread.messages.size}"
            } else {
                "${thread.messages.size}"
            }
            topRow.addView(TextView(this).apply {
                text = badgeText
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTypeface(null, Typeface.BOLD)
                setTextColor(if (!isRead) Color.WHITE else palette.textSecondary)
                background = roundedRect(if (!isRead) palette.todayBlue else palette.chipBg, dp(8).toFloat())
                setPadding(dp(6), dp(1), dp(6), dp(1))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { leftMargin = dp(6) }
            })
        }

        val timeTv = TextView(this).apply {
            text = formatSmartTime(latest.receivedMillis, today, zone)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTextColor(if (!isRead) palette.todayBlue else palette.textMuted)
            setPadding(dp(8), 0, 0, 0)
        }
        topRow.addView(timeTv)
        bodyCol.addView(topRow)

        val subjectPrefix = buildString {
            if (thread.isHighImportance) append("❗ ")
            if (thread.isFlagged) append("★ ")
            if (thread.hasAttachments) append("📎 ")
        }
        bodyCol.addView(TextView(this).apply {
            text = "$subjectPrefix${latest.subject}"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            setTypeface(null, if (!isRead) Typeface.BOLD else Typeface.NORMAL)
            setTextColor(if (!isRead) palette.textPrimary else palette.textSecondary)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(3), 0, 0)
        })

        if (latest.bodyPreview.isNotBlank()) {
            bodyCol.addView(TextView(this).apply {
                text = latest.bodyPreview
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTextColor(palette.textMuted)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(3), 0, 0)
            })
        }

        if (showFolderTag) {
            val tags = thread.folderIds.mapNotNull { folderLabels[it] }.distinct()
            if (tags.isNotEmpty()) {
                val tagRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, dp(6), 0, 0)
                }
                for (tag in tags.take(3)) {
                    tagRow.addView(TextView(this).apply {
                        text = tag
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                        setTextColor(palette.textSecondary)
                        background = roundedRect(palette.chipBg, dp(8).toFloat())
                        setPadding(dp(7), dp(2), dp(7), dp(2))
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply { rightMargin = dp(5) }
                    })
                }
                bodyCol.addView(tagRow)
            }
        }

        card.addView(bodyCol)

        card.setOnClickListener {
            val target = thread.messages.firstOrNull { !MailPolicy.isEffectivelyRead(it, readState) } ?: latest
            startActivity(
                Intent(this, MailDetailActivity::class.java)
                    .putExtra(MailDetailActivity.EXTRA_MESSAGE_ID, target.id)
                    .putExtra(MailDetailActivity.EXTRA_THREAD_MODE, true),
            )
        }
        card.setOnLongClickListener {
            showThreadQuickMenu(thread)
            true
        }
        return card
    }

    private fun showThreadQuickMenu(thread: MailThread) {
        val ids = thread.messages.map { it.id }
        val latest = thread.latest
        val countSuffix = if (ids.size > 1) "（对话共 ${ids.size} 封）" else ""
        val actions = ArrayList<Pair<String, () -> Unit>>()
        if (thread.isRead) {
            actions += "标为未读$countSuffix" to {
                readState = MailStore.updateReadState(applicationContext) { MailPolicy.markUnread(it, listOf(latest.id)) }
                store.mailReadStateUpdatedAt = System.currentTimeMillis()
                renderAll()
            }
        } else {
            actions += "标为已读$countSuffix" to {
                readState = MailStore.updateReadState(applicationContext) { MailPolicy.markRead(it, ids) }
                store.mailReadStateUpdatedAt = System.currentTimeMillis()
                if (MailPolicy.unreadCount(activeMessages(), readState) == 0) MailNotifier.clear(applicationContext)
                renderAll()
            }
        }
        if (latest.webLink.isNotBlank()) {
            actions += "在网页版 Outlook 打开" to {
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(latest.webLink))) }
                    .onFailure { toast("无法打开链接") }
            }
        }
        actions += "复制邮件主题" to {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("subject", latest.subject))
            toast("已复制主题")
        }
        AlertDialog.Builder(this)
            .setTitle(latest.subject)
            .setItems(actions.map { it.first }.toTypedArray()) { _, which -> actions[which].second() }
            .show()
    }

    private fun buildMessageCard(
        msg: CachedMailMessage,
        folderTag: String?,
        showFolderTag: Boolean,
        today: LocalDate,
        zone: ZoneId,
    ): View {
        val isRead = MailPolicy.isEffectivelyRead(msg, readState)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            background = roundedRect(
                palette.cardBg,
                dp(14).toFloat(),
                if (!isRead) palette.todayBlue else palette.divider,
                if (!isRead) dp(1) else 0,
            )
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) }
        }

        // Left avatar + unread dot
        val avatarCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(dp(40), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = dp(10)
            }
        }
        val colorPair = palette.eventPalettes[abs(msg.fromName.hashCode()) % palette.eventPalettes.size]
        val initial = msg.fromName.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?"
        val avatar = TextView(this).apply {
            text = initial
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(colorPair.text)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(colorPair.fill)
            }
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
        }
        avatarCol.addView(avatar)
        if (!isRead) {
            avatarCol.addView(View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(palette.todayBlue)
                }
                layoutParams = LinearLayout.LayoutParams(dp(7), dp(7)).apply { topMargin = dp(6) }
            })
        }
        card.addView(avatarCol)

        // Right content
        val bodyCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        // Sender + time row
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val senderTv = TextView(this).apply {
            text = msg.fromName
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            setTypeface(null, if (!isRead) Typeface.BOLD else Typeface.NORMAL)
            setTextColor(if (!isRead) palette.textPrimary else palette.textSecondary)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val timeTv = TextView(this).apply {
            text = formatSmartTime(msg.receivedMillis, today, zone)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTextColor(if (!isRead) palette.todayBlue else palette.textMuted)
            setPadding(dp(8), 0, 0, 0)
        }
        topRow.addView(senderTv)
        topRow.addView(timeTv)
        bodyCol.addView(topRow)

        // Subject + badges
        val subjectPrefix = buildString {
            if (msg.importance.equals("high", ignoreCase = true)) append("❗ ")
            if (msg.isFlagged) append("★ ")
            if (msg.hasAttachments) append("📎 ")
        }
        val subjectTv = TextView(this).apply {
            text = "$subjectPrefix${msg.subject}"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            setTypeface(null, if (!isRead) Typeface.BOLD else Typeface.NORMAL)
            setTextColor(if (!isRead) palette.textPrimary else palette.textSecondary)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(3), 0, 0)
        }
        bodyCol.addView(subjectTv)

        if (msg.bodyPreview.isNotBlank()) {
            bodyCol.addView(TextView(this).apply {
                text = msg.bodyPreview
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTextColor(palette.textMuted)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(3), 0, 0)
            })
        }

        if (showFolderTag && !folderTag.isNullOrBlank()) {
            val tagRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(6), 0, 0)
            }
            tagRow.addView(TextView(this).apply {
                text = folderTag
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                setTextColor(palette.textSecondary)
                background = roundedRect(palette.chipBg, dp(8).toFloat())
                setPadding(dp(7), dp(2), dp(7), dp(2))
            })
            bodyCol.addView(tagRow)
        }

        card.addView(bodyCol)

        card.setOnClickListener {
            startActivity(
                Intent(this, MailDetailActivity::class.java)
                    .putExtra(MailDetailActivity.EXTRA_MESSAGE_ID, msg.id)
                    .putExtra(MailDetailActivity.EXTRA_THREAD_MODE, false),
            )
        }
        card.setOnLongClickListener {
            showMessageQuickMenu(msg, isRead)
            true
        }
        return card
    }

    private fun showMessageQuickMenu(msg: CachedMailMessage, currentlyRead: Boolean) {
        val actions = ArrayList<Pair<String, () -> Unit>>()
        if (currentlyRead) {
            actions += "标为未读（仅本机）" to {
                readState = MailStore.updateReadState(applicationContext) { MailPolicy.markUnread(it, listOf(msg.id)) }
                store.mailReadStateUpdatedAt = System.currentTimeMillis()
                renderAll()
            }
        } else {
            actions += "标为已读（仅本机）" to {
                readState = MailStore.updateReadState(applicationContext) { MailPolicy.markRead(it, listOf(msg.id)) }
                store.mailReadStateUpdatedAt = System.currentTimeMillis()
                if (MailPolicy.unreadCount(snapshot.messages, readState) == 0) MailNotifier.clear(applicationContext)
                renderAll()
            }
        }
        if (msg.webLink.isNotBlank()) {
            actions += "在网页版 Outlook 打开" to {
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(msg.webLink))) }
                    .onFailure { toast("无法打开链接") }
            }
        }
        actions += "复制邮件主题" to {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("subject", msg.subject))
            toast("已复制主题")
        }
        AlertDialog.Builder(this)
            .setTitle(msg.subject)
            .setItems(actions.map { it.first }.toTypedArray()) { _, which -> actions[which].second() }
            .show()
    }

    private fun markVisibleAllRead() {
        val visiblePool = activeMessages()
        val unreadIds = MailPolicy.filterMessages(
            messages = visiblePool,
            readState = readState,
            folderId = selectedFolderId,
            unreadOnly = true,
            query = searchQuery,
        ).map { it.id }
        if (unreadIds.isEmpty()) {
            toast("当前列表没有未读邮件")
            return
        }
        readState = MailStore.updateReadState(applicationContext) { MailPolicy.markRead(it, unreadIds) }
        store.mailReadStateUpdatedAt = System.currentTimeMillis()
        if (MailPolicy.unreadCount(visiblePool, readState) == 0) {
            MailNotifier.clear(applicationContext)
        }
        renderAll()
        toast("已将 ${unreadIds.size} 封邮件标为已读")
    }

    private fun openFolderPicker() {
        if (store.tenantId.isEmpty() || store.clientId.isEmpty() || store.refreshToken.isEmpty()) {
            toast("请先在设置页填写 Tenant ID / Client ID / Refresh token")
            startActivity(Intent(this, MainActivity::class.java))
            return
        }
        startActivity(Intent(this, MailFolderPickerActivity::class.java))
    }

    private fun triggerMailRefresh() {
        if (store.selectedMailFolders.isEmpty()) {
            openFolderPicker()
            return
        }
        SyncWorker.syncMailNow(this)
        toast("正在同步邮件…")
    }

    private fun emptyCard(title: String, subtitle: String, ctaLabel: String, onCta: () -> Unit): View =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = roundedRect(palette.cardBg, dp(16).toFloat())
            setPadding(dp(24), dp(32), dp(24), dp(28))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(24) }
            addView(TextView(this@MailActivity).apply {
                text = title
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                setTypeface(null, Typeface.BOLD)
                setTextColor(palette.textPrimary)
                gravity = Gravity.CENTER
            })
            addView(TextView(this@MailActivity).apply {
                text = subtitle
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setTextColor(palette.textSecondary)
                gravity = Gravity.CENTER
                setPadding(0, dp(8), 0, dp(18))
            })
            addView(TextView(this@MailActivity).apply {
                text = ctaLabel
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.WHITE)
                background = roundedRect(palette.todayBlue, dp(12).toFloat())
                setPadding(dp(20), dp(10), dp(20), dp(10))
                setOnClickListener { onCta() }
            })
        }

    private fun formatSmartTime(millis: Long, today: LocalDate, zone: ZoneId): String {
        if (millis <= 0L) return ""
        val zdt = Instant.ofEpochMilli(millis).atZone(zone)
        val date = zdt.toLocalDate()
        return when {
            date == today -> zdt.format(DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT))
            date == today.minusDays(1) -> "昨天 " + zdt.format(DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT))
            date.year == today.year -> zdt.format(DateTimeFormatter.ofPattern("M/d", Locale.ROOT))
            else -> zdt.format(DateTimeFormatter.ofPattern("yyyy/M/d", Locale.ROOT))
        }
    }

    private fun pillButton(label: String, bgColor: Int, textColor: Int, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(textColor)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = roundedRect(bgColor, dp(14).toFloat())
            setOnClickListener { onClick() }
        }

    private fun spacer(widthPx: Int): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(widthPx, 1)
    }

    private fun roundedRect(
        fillColor: Int,
        radiusPx: Float,
        strokeColor: Int = Color.TRANSPARENT,
        strokeWidthPx: Int = 0,
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = radiusPx
        setColor(fillColor)
        if (strokeWidthPx > 0 && strokeColor != Color.TRANSPARENT) {
            setStroke(strokeWidthPx, strokeColor)
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
