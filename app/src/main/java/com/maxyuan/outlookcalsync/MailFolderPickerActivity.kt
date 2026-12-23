package com.maxyuan.outlookcalsync

import android.app.AlertDialog
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.LinearLayout.LayoutParams
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import androidx.core.view.isVisible
import kotlinx.coroutines.runBlocking
import kotlin.concurrent.thread

/** Selections persist immediately. Ordering remains available even when Outlook is offline. */
class MailFolderPickerActivity : MailScreen() {
    private lateinit var store: SecureStore
    private lateinit var tabs: LinearLayout
    private lateinit var search: LinearLayout
    private lateinit var list: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var done: TextView
    private lateinit var refresh: View
    private var allFolders = emptyList<MailFolder>()
    private val selectedFolders = ArrayList<CachedMailFolder>()
    private var sorting = false
    private var query = ""
    private var loadingFolders = false
    private var failure: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = SecureStore(this)
        selectedFolders.addAll(store.selectedMailFolders)
        sorting = savedInstanceState?.getBoolean("sorting") == true
        query = savedInstanceState?.getString("query").orEmpty()
        buildUi()
        loadFolders()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("sorting", sorting)
        outState.putString("query", query)
    }

    private fun buildUi() {
        val root = column()
        val toolbar = row().apply {
            pad(6, 6)
            addView(action(R.drawable.mail_back, "返回") { finish() })
            addView(label("邮件文件夹", 21f, ink, true), fillWidth())
            refresh = action(R.drawable.mail_refresh, "刷新文件夹") { loadFolders() }
            addView(refresh)
            addView(action(R.drawable.mail_settings, "同步设置") { showSettings() })
        }
        root.addView(toolbar)
        tabs = row()
        root.addView(tabs)
        root.addView(line())
        search = searchField("搜索名称或文件夹路径", query) {
            query = it
            renderRows()
            scroll.scrollTo(0, 0)
        }
        (search.layoutParams as LayoutParams).apply { topMargin = dp(14); bottomMargin = dp(8) }
        root.addView(search)
        list = column().apply { setPadding(0, 0, 0, dp(16)) }
        scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(list)
        }
        root.addView(scroll, fillHeight())
        val footer = column().apply {
            addView(line())
            addView(label("选择自动保存，已读标记仅保留在本机", 12f, secondary).apply {
                gravity = Gravity.CENTER
                pad(0, 9)
            })
            done = primaryButton("") {
                saveSelection()
                if (selectedFolders.isNotEmpty()) {
                    SyncWorker.syncMailNow(this@MailFolderPickerActivity)
                    toast("正在同步所选文件夹…")
                }
                finish()
            }
            addView(done, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                setMargins(dp(18), 0, dp(18), dp(12))
            })
        }
        root.addView(footer)
        showScreen(root, listOf(toolbar, footer))
    }

    private fun switchTab(order: Boolean) {
        if (sorting == order) return
        hideKeyboard()
        sorting = order
        renderFolderList()
        scroll.scrollTo(0, 0)
    }

    private fun renderFolderList() {
        refresh.isEnabled = !loadingFolders
        refresh.alpha = if (loadingFolders) 0.4f else 1f
        search.isVisible = !sorting
        tabs.removeAllViews()
        tabs.addView(tab("全部文件夹", 0, !sorting) { switchTab(false) }, fillWidth())
        tabs.addView(tab("调整顺序", selectedFolders.size, sorting) { switchTab(true) }, fillWidth())
        done.text = if (selectedFolders.isEmpty()) "完成" else "同步 ${selectedFolders.size} 个文件夹"
        renderRows()
    }

    private fun renderRows() {
        list.removeAllViews()
        if (sorting) {
            val hint = if (selectedFolders.isEmpty()) "请先在「全部文件夹」中勾选要同步的文件夹。"
                else "此顺序用于邮件页顶部的文件夹标签。"
            list.addView(note(hint))
            selectedFolders.forEachIndexed { i, folder -> addOrderRow(folder, i) }
            return
        }

        when {
            loadingFolders -> list.addView(note("正在获取 Outlook 文件夹…"))
            failure != null -> {
                list.addView(note("无法更新文件夹：$failure", danger))
                list.addView(primaryButton("重试", ::loadFolders), LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                    marginStart = dp(18)
                })
            }
            allFolders.isEmpty() -> list.addView(note("没有可访问的文件夹。"))
        }
        if (allFolders.isEmpty()) return
        val q = query.trim()
        val visible = if (q.isBlank()) allFolders else allFolders.filter {
            it.displayName.contains(q, ignoreCase = true) || it.fullPath.contains(q, ignoreCase = true)
        }
        if (visible.isEmpty()) {
            list.addView(note("找不到匹配的文件夹，请尝试其他名称或路径。"))
            return
        }
        val selectedIds = selectedFolders.mapTo(HashSet()) { it.id }
        for (folder in visible) addFolderRow(folder, folder.id in selectedIds, q.isEmpty())
    }

    private fun note(message: String, color: Int = secondary) = label(message, 14f, color).apply {
        maxLines = Int.MAX_VALUE
        pad(18, 14)
    }

    private fun addFolderRow(folder: MailFolder, selected: Boolean, indent: Boolean) {
        val offset = if (indent) folder.depth.coerceIn(0, 4) * 12 else 0
        val cell = row().apply {
            setPadding(dp(18 + offset), dp(12), dp(12), dp(12))
            minimumHeight = dp(68)
            background = ripple()
            isFocusable = true
        }
        cell.addView(symbol(R.drawable.mail_folder, if (selected) accent else secondary, 40).apply {
            background = shape(if (selected) selectedBg else wash, 12)
            pad(9, 9)
        })
        val info = column().apply {
            pad(12, 0)
            addView(label(folder.displayName, 16f, ink, selected).apply { maxLines = 2 })
            val path = if (folder.depth == 0) "" else folder.fullPath.substringBeforeLast(" / ", "")
            val subtitle = buildList {
                if (path.isNotEmpty()) add(path)
                if (folder.unreadItemCount > 0) add("${folder.unreadItemCount} 未读")
                add("${folder.totalItemCount} 封")
            }
            addView(label(subtitle.joinToString("  ·  "), 13f, muted).apply {
                maxLines = 2
                setPadding(0, dp(3), 0, 0)
            })
        }
        cell.addView(info, fillWidth())
        val box = CheckBox(this).apply {
            isChecked = selected
            isFocusable = false
            isClickable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        cell.addView(box)
        cell.contentDescription = "${folder.fullPath}，${folder.unreadItemCount} 封未读，共 ${folder.totalItemCount} 封，" +
            if (selected) "已选择" else "未选择"
        cell.setOnClickListener {
            if (selected) selectedFolders.removeAll { it.id == folder.id }
            else selectedFolders.add(CachedMailFolder(folder.id, folder.displayName, folder.fullPath))
            saveSelection()
            renderFolderList()
        }
        list.addView(cell)
        list.addView(line(), LayoutParams(MATCH_PARENT, dp(1)).apply { marginStart = dp(70 + offset) })
    }

    private fun addOrderRow(folder: CachedMailFolder, index: Int) {
        val cell = row().apply {
            minimumHeight = dp(72)
            setPadding(dp(16), dp(6), dp(6), dp(6))
        }
        cell.addView(label("${index + 1}", 14f, accent, true).apply {
            gravity = Gravity.CENTER
            background = shape(selectedBg, 12)
        }, dp(36), dp(36))
        cell.addView(column().apply {
            setPadding(dp(12), 0, 0, 0)
            addView(label(folder.displayName, 15f, ink, true).apply { maxLines = 2 })
            if (folder.fullPath != folder.displayName) addView(label(folder.fullPath, 12f, muted))
        }, fillWidth())
        fun move(icon: Int, title: String, target: Int) {
            val enabled = target in selectedFolders.indices && target != index
            cell.addView(action(icon, "$title ${folder.displayName}") {
                applyReorder(MailPolicy.reorderFolders(selectedFolders, folder.id, target))
                if (target == 0) scroll.smoothScrollTo(0, 0)
            }.apply {
                isEnabled = enabled
                alpha = if (enabled) 1f else .25f
            })
        }
        move(R.drawable.mail_top, "置顶", 0)
        move(R.drawable.mail_up, "上移", index - 1)
        move(R.drawable.mail_down, "下移", index + 1)
        list.addView(cell)
        list.addView(line(), LayoutParams(MATCH_PARENT, dp(1)).apply { marginStart = dp(64) })
    }

    private fun showSettings() {
        val content = column().apply { pad(22, 14) }
        content.addView(label("每个文件夹的缓存上限", 15f, ink, true))
        val limits = row().apply { pad(0, 8) }
        fun showLimits() {
            limits.removeAllViews()
            for (count in MailPolicy.MAX_PER_FOLDER_OPTIONS) {
                val selected = store.mailMaxPerFolder == count
                val option = label("$count 封", 14f, if (selected) accent else secondary, selected).apply {
                    minimumHeight = dp(48)
                    gravity = Gravity.CENTER
                    background = ripple(if (selected) selectedBg else wash, 12)
                    isFocusable = true
                    isSelected = selected
                    setOnClickListener {
                        store.mailMaxPerFolder = count
                        showLimits()
                    }
                }
                limits.addView(option, fillWidth().apply { marginEnd = dp(4) })
            }
        }
        showLimits()
        content.addView(limits)
        content.addView(Switch(this).apply {
            text = "新邮件提醒"
            textSize = 15f
            setTextColor(ink)
            minimumHeight = dp(58)
            isChecked = store.mailNotifyEnabled
            setOnCheckedChangeListener { _, checked -> store.mailNotifyEnabled = checked }
        })
        content.addView(line())
        val clear = label("清空本地邮件缓存", 15f, danger).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(54)
            background = ripple()
            isFocusable = true
        }
        content.addView(clear)
        val dialog = AlertDialog.Builder(this).setTitle("同步设置")
            .setView(ScrollView(this).apply { addView(content) })
            .setPositiveButton("完成", null).show()
        clear.setOnClickListener {
            dialog.dismiss()
            confirmClearCache()
        }
    }

    private fun loadFolders() {
        if (loadingFolders) return
        loadingFolders = true
        failure = null
        renderFolderList()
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
                    failure = err.message ?: "请检查网络后重试"
                    renderFolderList()
                }
            }
        }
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
}
