package com.maxyuan.outlookcalsync

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.runBlocking
import java.util.Locale
import kotlin.concurrent.thread

/** 勾选要同步的 Outlook 邮件文件夹（支持子文件夹层级与搜索），选择立即保存。 */
class MailFolderPickerActivity : Activity() {
    private lateinit var store: SecureStore
    private lateinit var palette: UiPalette
    private lateinit var statusView: TextView
    private lateinit var retryBtn: TextView
    private lateinit var searchInput: EditText
    private lateinit var listContainer: LinearLayout
    private lateinit var limitStrip: LinearLayout
    private lateinit var notifyChip: TextView

    private var allFolders: List<MailFolder> = emptyList()
    private val selectedFolders = ArrayList<CachedMailFolder>()
    private var loadingFolders: Boolean = false
    private var query: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = SecureStore(this)
        palette = UiPalette.from(this)
        selectedFolders.addAll(store.selectedMailFolders)
        buildUi()
        renderFolderList()
        loadFolders()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(palette.bg)
        }

        // Top bar
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(12), dp(14), dp(8))
        }
        val backBtn = TextView(this).apply {
            text = "‹"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            setTextColor(palette.textPrimary)
            setPadding(dp(8), dp(2), dp(12), dp(2))
            setOnClickListener { finish() }
        }
        val title = TextView(this).apply {
            text = "选择邮件文件夹"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(palette.textPrimary)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val reloadBtn = pillButton("刷新目录", palette.chipBg, palette.textPrimary) { loadFolders() }
        header.addView(backBtn)
        header.addView(title)
        header.addView(reloadBtn)
        root.addView(header)

        val subtitle = TextView(this).apply {
            text = "仅同步已勾选的文件夹，只读（Mail.Read），已读状态仅保存在本机。"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(palette.textSecondary)
            setPadding(dp(16), 0, dp(16), dp(8))
        }
        root.addView(subtitle)

        // Settings strip: max messages per folder + notification toggle
        val settingsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(2), dp(16), dp(8))
        }
        settingsRow.addView(TextView(this).apply {
            text = "每目录上限:"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(palette.textMuted)
            setPadding(0, 0, dp(6), 0)
        })
        limitStrip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        notifyChip = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            setOnClickListener {
                store.mailNotifyEnabled = !store.mailNotifyEnabled
                renderSettingsStrip()
            }
        }
        settingsRow.addView(limitStrip)
        settingsRow.addView(notifyChip)
        root.addView(settingsRow)
        renderSettingsStrip()

        // Search input
        val searchWrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(2), dp(16), dp(8))
        }
        val searchBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedRect(palette.cardBg, dp(12).toFloat(), palette.divider, dp(1))
            setPadding(dp(12), dp(4), dp(8), dp(4))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        searchInput = EditText(this).apply {
            hint = "搜索文件夹名或路径…"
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
                    query = s?.toString().orEmpty()
                    renderFolderList()
                }
            })
        }
        val clearBtn = TextView(this).apply {
            text = "✕"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(palette.textMuted)
            setPadding(dp(8), dp(4), dp(6), dp(4))
            setOnClickListener { searchInput.setText("") }
        }
        searchBox.addView(searchInput)
        searchBox.addView(clearBtn)
        searchWrap.addView(searchBox)
        root.addView(searchWrap)

        // Status row
        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(2), dp(16), dp(6))
        }
        statusView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(palette.textSecondary)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        retryBtn = pillButton("重试", palette.todayBlue, Color.WHITE) { loadFolders() }.apply {
            visibility = View.GONE
        }
        statusRow.addView(statusView)
        statusRow.addView(retryBtn)
        root.addView(statusRow)

        // Scrollable list
        listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(4), dp(14), dp(16))
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            addView(listContainer)
        }
        root.addView(scroll)

        // Bottom actions
        val bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(palette.cardBg)
            setPadding(dp(14), dp(10), dp(14), dp(12))
        }
        val clearCacheBtn = pillButton("清空缓存", palette.chipBg, palette.textSecondary) {
            confirmClearCache()
        }
        val syncNowBtn = TextView(this).apply {
            text = "完成并立即同步邮件"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = roundedRect(palette.todayBlue, dp(12).toFloat())
            setPadding(dp(16), dp(10), dp(16), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = dp(10)
            }
            setOnClickListener {
                saveSelection()
                if (selectedFolders.isEmpty()) {
                    toast("未勾选任何文件夹")
                } else {
                    SyncWorker.syncMailNow(this@MailFolderPickerActivity)
                    toast("已保存，正在同步所选文件夹…")
                }
                finish()
            }
        }
        bottomBar.addView(clearCacheBtn)
        bottomBar.addView(syncNowBtn)
        root.addView(bottomBar)

        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
    }

    private fun renderSettingsStrip() {
        limitStrip.removeAllViews()
        val cur = store.mailMaxPerFolder
        for (opt in MailPolicy.MAX_PER_FOLDER_OPTIONS) {
            val active = opt == cur
            val chip = TextView(this).apply {
                text = "$opt"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTypeface(null, Typeface.BOLD)
                setTextColor(if (active) Color.WHITE else palette.textSecondary)
                background = roundedRect(if (active) palette.todayBlue else palette.chipBg, dp(10).toFloat())
                setPadding(dp(9), dp(4), dp(9), dp(4))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { rightMargin = dp(5) }
                setOnClickListener {
                    store.mailMaxPerFolder = opt
                    renderSettingsStrip()
                }
            }
            limitStrip.addView(chip)
        }
        val on = store.mailNotifyEnabled
        notifyChip.text = if (on) "通知: 开" else "通知: 关"
        notifyChip.setTextColor(if (on) Color.WHITE else palette.textSecondary)
        notifyChip.background = roundedRect(if (on) palette.todayBlue else palette.chipBg, dp(10).toFloat())
    }

    private fun loadFolders() {
        loadingFolders = true
        statusView.text = "正在拉取 Outlook 邮件文件夹列表…"
        retryBtn.visibility = View.GONE
        val app = applicationContext
        thread(name = "load-mail-folders") {
            val result = runCatching {
                runBlocking {
                    SyncWorker.withSyncLock {
                        val s = SecureStore(app)
                        val client = GraphClient(s)
                        val token = client.accessToken(GraphClient.MAIL_SCOPE)
                        try {
                            client.fetchMailFolders(token)
                        } catch (e: GraphException) {
                            if (e.statusCode == 401) {
                                GraphClient.clearTokenCache()
                                client.fetchMailFolders(client.accessToken(GraphClient.MAIL_SCOPE, forceRefresh = true))
                            } else {
                                throw e
                            }
                        }
                    }
                }
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                loadingFolders = false
                result.onSuccess { folders ->
                    allFolders = folders
                    MailStore.saveFolderDirectory(app, folders.associate { it.id to it.fullPath })
                    // 同步更新已选目录的最新路径与显示名，同时保持用户自定义顺序
                    val byId = folders.associateBy { it.id }
                    for (i in selectedFolders.indices) {
                        val latest = byId[selectedFolders[i].id]
                        if (latest != null) {
                            selectedFolders[i] = CachedMailFolder(latest.id, latest.displayName, latest.fullPath)
                        }
                    }
                    saveSelection()
                    renderFolderList()
                }
                result.onFailure { err ->
                    statusView.text = "加载目录树失败: ${err.message}（上方仍可调整已选目录顺序）"
                    retryBtn.visibility = View.VISIBLE
                    renderFolderList()
                }
            }
        }
    }

    private fun renderFolderList() {
        listContainer.removeAllViews()
        val q = query.trim().lowercase(Locale.ROOT)
        val selectedIdSet = selectedFolders.mapTo(HashSet()) { it.id }

        // 1. 已选目录顺序区块（无需等网络即可直接调整）
        if (selectedFolders.isNotEmpty() && q.isEmpty()) {
            listContainer.addView(sectionHeading("已选目录顺序（共 ${selectedFolders.size} 个 · 顶部栏从左到右显示）"))
            for ((idx, folder) in selectedFolders.withIndex()) {
                listContainer.addView(buildOrderRow(folder, idx, selectedFolders.size))
            }
        }

        // 2. Outlook 全量目录树
        if (allFolders.isEmpty()) {
            if (!loadingFolders && retryBtn.visibility != View.VISIBLE) {
                statusView.text = "未发现可访问的邮件文件夹"
            }
            return
        }
        retryBtn.visibility = View.GONE
        val visible = if (q.isEmpty()) allFolders else allFolders.filter {
            it.displayName.lowercase(Locale.ROOT).contains(q) ||
                it.fullPath.lowercase(Locale.ROOT).contains(q)
        }
        statusView.text = "已勾选 ${selectedFolders.size} 个（共 ${allFolders.size} 个文件夹）"

        if (selectedFolders.isNotEmpty() && q.isEmpty()) {
            listContainer.addView(sectionHeading("全部 Outlook 文件夹", topPaddingDp = 10))
        }

        for (folder in visible) {
            val checked = folder.id in selectedIdSet
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundedRect(
                    if (checked) palette.eventPalettes[0].fill else palette.cardBg,
                    dp(12).toFloat(),
                    if (checked) palette.todayBlue else palette.divider,
                    dp(1),
                )
                val indent = if (q.isEmpty()) dp(folder.depth.coerceAtMost(4) * 16) else 0
                setPadding(dp(12), dp(10), dp(12), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    leftMargin = indent
                    bottomMargin = dp(6)
                }
            }

            val cb = CheckBox(this).apply {
                isChecked = checked
                isClickable = false
                isFocusable = false
            }
            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(6), 0, dp(8), 0)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val nameTv = TextView(this).apply {
                val prefix = if (folder.depth > 0 && q.isEmpty()) "└ " else ""
                text = "$prefix${folder.displayName}"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTypeface(null, if (checked || folder.depth == 0) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(palette.textPrimary)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            textCol.addView(nameTv)
            if (folder.depth > 0) {
                textCol.addView(TextView(this).apply {
                    text = folder.fullPath
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    setTextColor(palette.textMuted)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
            }

            val countsTv = TextView(this).apply {
                text = if (folder.unreadItemCount > 0) {
                    "${folder.unreadItemCount} 未读 / ${folder.totalItemCount}"
                } else {
                    "${folder.totalItemCount} 封"
                }
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setTextColor(if (folder.unreadItemCount > 0) palette.todayBlue else palette.textMuted)
            }

            row.addView(cb)
            row.addView(textCol)
            row.addView(countsTv)
            row.setOnClickListener {
                val existingIdx = selectedFolders.indexOfFirst { it.id == folder.id }
                if (existingIdx >= 0) {
                    selectedFolders.removeAt(existingIdx)
                } else {
                    selectedFolders.add(CachedMailFolder(folder.id, folder.displayName, folder.fullPath))
                }
                saveSelection()
                renderFolderList()
            }
            listContainer.addView(row)
        }
    }

    private fun sectionHeading(text: String, topPaddingDp: Int = 2): TextView = TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setTypeface(null, Typeface.BOLD)
        setTextColor(palette.textSecondary)
        setPadding(dp(2), dp(topPaddingDp), dp(2), dp(6))
    }

    private fun buildOrderRow(folder: CachedMailFolder, idx: Int, total: Int): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedRect(palette.cardBg, dp(11).toFloat(), palette.divider, dp(1))
            setPadding(dp(10), dp(8), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(6) }
        }

        val numBadge = TextView(this).apply {
            text = "${idx + 1}"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = roundedRect(palette.todayBlue, dp(11).toFloat())
            layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)).apply { rightMargin = dp(9) }
        }

        val shortLabel = MailPolicy.shortFolderLabel(folder, selectedFolders)
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, dp(6), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        textCol.addView(TextView(this).apply {
            text = shortLabel
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(palette.textPrimary)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        if (folder.fullPath.isNotBlank() && folder.fullPath != shortLabel) {
            textCol.addView(TextView(this).apply {
                text = folder.fullPath
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTextColor(palette.textMuted)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
        }

        val topBtn = orderActionBtn("顶", enabled = idx > 0) {
            applyReorder(MailPolicy.reorderFolders(selectedFolders, folder.id, 0))
        }
        val upBtn = orderActionBtn("↑", enabled = idx > 0) {
            applyReorder(MailPolicy.moveFolderBy(selectedFolders, folder.id, -1))
        }
        val downBtn = orderActionBtn("↓", enabled = idx < total - 1, rightMarginDp = 0) {
            applyReorder(MailPolicy.moveFolderBy(selectedFolders, folder.id, +1))
        }

        row.addView(numBadge)
        row.addView(textCol)
        row.addView(topBtn)
        row.addView(upBtn)
        row.addView(downBtn)
        return row
    }

    private fun orderActionBtn(
        label: String,
        enabled: Boolean,
        rightMarginDp: Int = 5,
        onClick: () -> Unit,
    ): TextView = TextView(this).apply {
        text = label
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        setTypeface(null, Typeface.BOLD)
        gravity = Gravity.CENTER
        setTextColor(if (enabled) palette.textPrimary else palette.textMuted)
        alpha = if (enabled) 1f else 0.35f
        background = roundedRect(palette.chipBg, dp(8).toFloat())
        layoutParams = LinearLayout.LayoutParams(dp(34), dp(30)).apply {
            rightMargin = dp(rightMarginDp)
        }
        isEnabled = enabled
        if (enabled) setOnClickListener { onClick() }
    }

    private fun applyReorder(next: List<CachedMailFolder>) {
        if (next == selectedFolders) return
        selectedFolders.clear()
        selectedFolders.addAll(next)
        saveSelection()
        renderFolderList()
    }

    private fun saveSelection() {
        store.selectedMailFolders = selectedFolders.toList()
    }

    private fun confirmClearCache() {
        AlertDialog.Builder(this)
            .setTitle("清空本地邮件缓存")
            .setMessage("将删除本机已缓存的邮件列表、正文、附件及本地已读记录（不影响 Outlook 原数据）。确定继续？")
            .setNegativeButton("取消", null)
            .setPositiveButton("清空") { _, _ ->
                MailStore.clearAll(applicationContext)
                MailNotifier.clear(applicationContext)
                store.mailSentFolderId = ""
                store.mailDeletedFolderId = ""
                store.mailCacheUpdatedAt = System.currentTimeMillis()
                store.lastMailResult = ""
                toast("已清空本地邮件缓存")
            }
            .show()
    }

    private fun pillButton(label: String, bgColor: Int, textColor: Int, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(textColor)
            setPadding(dp(11), dp(6), dp(11), dp(6))
            background = roundedRect(bgColor, dp(14).toFloat())
            setOnClickListener { onClick() }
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
