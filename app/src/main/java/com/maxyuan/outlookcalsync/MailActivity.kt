package com.maxyuan.outlookcalsync

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.text.SpannableString
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.LinearLayout.LayoutParams
import android.widget.ListView
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.graphics.toColorInt
import androidx.core.net.toUri
import androidx.core.view.isVisible
import java.time.LocalDate
import java.time.ZoneId

/** Folder tabs scope the inbox; search and the unread switch compose with that selection. */
class MailActivity : MailScreen() {
    private lateinit var store: SecureStore
    private lateinit var status: TextView
    private lateinit var error: TextView
    private lateinit var unreadFilter: TextView
    private lateinit var search: LinearLayout
    private lateinit var tabs: LinearLayout
    private lateinit var tabScroll: HorizontalScrollView
    private lateinit var list: ListView
    private lateinit var empty: LinearLayout
    private val adapter = InboxAdapter()

    private val compactTitle by lazy {
        val config = resources.configuration
        config.screenWidthDp < 360 || config.fontScale > 1.1f
    }
    private var configured = false
    private var pool = emptyList<CachedMailMessage>()
    private var folders = emptyList<CachedMailFolder>()
    private var folderLabels = emptyMap<String, String>()
    private var readState = MailReadState.EMPTY
    private var selectedFolderId: String? = null
    private var groupByConversation = true
    private var unreadOnly = false
    private var query = ""
    private var updatedAt = 0L

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key in setOf("mailCacheUpdatedAt", "mailReadStateUpdatedAt", "lastMailResult", "mailSelectedFolders")) {
            reload()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = SecureStore(this)
        groupByConversation = store.mailGroupByConversation
        selectedFolderId = savedInstanceState?.getString("folder")
        unreadOnly = savedInstanceState?.getBoolean("unread") == true
        query = savedInstanceState?.getString("query").orEmpty()
        buildUi()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("folder", selectedFolderId)
        outState.putBoolean("unread", unreadOnly)
        outState.putString("query", query)
    }

    override fun onResume() {
        super.onResume()
        store.listen(prefsListener)
        reload()
    }

    override fun onPause() {
        store.unlisten(prefsListener)
        super.onPause()
    }

    private fun buildUi() {
        val root = column()
        val toolbar = row().apply {
            setPadding(dp(12), dp(8), dp(6), dp(6))
            addView(android.widget.ImageView(context).apply {
                setImageResource(R.drawable.ic_outlook_mail)
            }, dp(48), dp(48))
            status = label("", 12f, secondary)
            addView(column().apply {
                pad(6, 0)
                addView(label(if (compactTitle) "邮件" else "Outlook Mail", 21f, ink, true))
                addView(status)
            }, fillWidth())
            addView(action(R.drawable.mail_folder, "管理文件夹") { openFolderPicker() })
            addView(action(R.drawable.mail_refresh, "同步邮件") { triggerMailRefresh() })
            addView(action(R.drawable.mail_more, "更多操作", ::showMenu))
        }
        root.addView(toolbar)

        unreadFilter = label("未读", 14f, secondary, true).apply {
            gravity = Gravity.CENTER
            minimumHeight = dp(48)
            pad(14, 0)
            isFocusable = true
            compoundDrawablePadding = dp(5)
            setOnClickListener {
                unreadOnly = !unreadOnly
                renderList(reset = true)
            }
        }
        val hint = if (compactTitle) "搜索邮件" else "搜索发件人、主题或摘要"
        search = searchField(hint, query, unreadFilter) {
            query = it
            renderList(reset = true)
        }
        root.addView(search)
        tabs = row().apply { pad(5, 0) }
        tabScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(tabs)
        }
        root.addView(tabScroll)
        root.addView(line())
        error = label("", 13f, danger).apply {
            maxLines = 2
            pad(16, 9)
            background = ripple(wash)
            setOnClickListener {
                AlertDialog.Builder(context).setTitle("同步详情").setMessage(store.lastMailResult)
                    .setPositiveButton("重新同步") { _, _ -> triggerMailRefresh() }
                    .setNegativeButton("关闭", null).show()
            }
        }
        root.addView(error)
        list = ListView(this).apply {
            divider = null
            isVerticalScrollBarEnabled = false
            setAdapter(this@MailActivity.adapter)
            setOnItemClickListener { _, _, index, _ -> openThread(this@MailActivity.adapter.getItem(index)) }
            setOnItemLongClickListener { _, _, index, _ ->
                showThreadQuickMenu(this@MailActivity.adapter.getItem(index))
                true
            }
        }
        root.addView(list, fillHeight())
        empty = column().apply {
            gravity = Gravity.CENTER
            pad(26, 20)
        }
        val placeholder = ScrollView(this).apply {
            isFillViewport = true
            addView(empty)
        }
        root.addView(placeholder, fillHeight())
        list.emptyView = placeholder
        showScreen(root, listOf(toolbar))
    }

    private fun showMenu(anchor: View) {
        PopupMenu(this, anchor).apply {
            menu.add("按对话分组").apply {
                isCheckable = true
                isChecked = groupByConversation
                setOnMenuItemClickListener {
                    groupByConversation = !groupByConversation
                    store.mailGroupByConversation = groupByConversation
                    renderList(reset = true)
                    true
                }
            }
            menu.add("当前列表全部标为已读").setOnMenuItemClickListener {
                markVisibleAllRead()
                true
            }
            menu.add("文件夹与同步设置").setOnMenuItemClickListener { openFolderPicker(); true }
            show()
        }
    }

    private fun reload() {
        val snapshot = MailStore.loadSnapshot(applicationContext)
        readState = MailStore.loadReadState(applicationContext)
        configured = store.tenantId.isNotEmpty() && store.clientId.isNotEmpty() && store.refreshToken.isNotEmpty()
        val selected = store.selectedMailFolders
        folders = selected.ifEmpty { snapshot.folders }
        folderLabels = folders.associate { it.id to MailPolicy.shortFolderLabel(it, folders) }
        if (selectedFolderId !in folderLabels.keys) selectedFolderId = null
        pool = if (selected.isEmpty()) snapshot.messages else snapshot.messages.filter { it.folderId in folderLabels }
        updatedAt = snapshot.updatedAtMillis
        renderHeader()
        renderList()
    }

    private fun renderHeader() {
        val counts = pool.filterNot { MailPolicy.isEffectivelyRead(it, readState) }
            .groupingBy { it.folderId }.eachCount()
        val last = store.lastMailResult
        val zone = ZoneId.systemDefault()
        val date = MailPresentation.dateLabel(updatedAt, LocalDate.now(zone), zone)
        val time = MailPresentation.time(updatedAt, zone)
        val update = if (date == "今天") "$time 更新" else "$date 更新"
        status.text = when {
            !configured -> "尚未连接 Outlook"
            last.contains("同步邮件中") -> "正在同步…"
            folders.isEmpty() -> "尚未选择文件夹"
            updatedAt == 0L -> "已选 ${folders.size} 个文件夹"
            compactTitle -> update
            else -> "${pool.size} 封邮件  ·  $update"
        }
        error.isVisible = last.contains("失败") || last.contains("部分成功")
        error.text = getString(R.string.mail_sync_issue, last)
        tabs.removeAllViews()
        search.isVisible = folders.isNotEmpty() && configured
        tabScroll.isVisible = search.isVisible
        fun addTab(folder: CachedMailFolder?, name: String, count: Int) {
            val active = selectedFolderId == folder?.id
            val item = tab(name, count, active) {
                selectedFolderId = folder?.id
                renderHeader()
                renderList(reset = true)
            }
            if (folder != null && folders.size > 1) {
                item.setOnLongClickListener { showFolderOrderDialog(folder); true }
            }
            tabs.addView(item)
            if (active) item.post {
                val x = item.left - (tabScroll.width - item.width) / 2
                tabScroll.scrollTo(x.coerceAtLeast(0), 0)
            }
        }
        addTab(null, "全部", counts.values.sum())
        folders.forEach { addTab(it, folderLabels.getValue(it.id), counts[it.id] ?: 0) }
    }

    private fun renderList(reset: Boolean = false) {
        val color = if (unreadOnly) accent else secondary
        unreadFilter.apply {
            setTextColor(color)
            isSelected = unreadOnly
            contentDescription = if (unreadOnly) "显示全部邮件" else "仅看未读邮件"
            background = ripple(if (unreadOnly) selectedBg else Color.TRANSPARENT, 14)
            val icon = requireNotNull(getDrawable(R.drawable.mail_filter)).mutate()
            icon.setTint(color)
            icon.setBounds(0, 0, dp(18), dp(18))
            setCompoundDrawablesRelative(icon, null, null, null)
        }
        val rows = if (configured && folders.isNotEmpty()) {
            MailPresentation.rows(pool, readState, selectedFolderId, unreadOnly, query, groupByConversation)
        } else emptyList()
        if (rows.isEmpty()) renderEmpty()
        adapter.replace(rows)
        if (reset) list.setSelection(0)
    }

    private fun renderEmpty() {
        empty.removeAllViews()
        fun state(icon: Int, title: String, body: String, button: String, click: () -> Unit) {
            empty.addView(symbol(icon, accent, 74).apply {
                background = shape(selectedBg, 26)
                pad(19, 19)
            })
            empty.addView(label(title, 21f, ink, true).apply {
                gravity = Gravity.CENTER
                maxLines = 3
                setPadding(0, dp(18), 0, dp(6))
            })
            empty.addView(label(body, 15f, secondary).apply {
                maxLines = 6
                gravity = Gravity.CENTER
                maxWidth = dp(340)
                setLineSpacing(dp(3).toFloat(), 1f)
                setPadding(0, 0, 0, dp(22))
            })
            empty.addView(primaryButton(button, click), WRAP_CONTENT, WRAP_CONTENT)
        }
        when {
            !configured -> state(R.drawable.mail_unread, "连接 Outlook", "在同步设置中填写账号凭据，即可选择要查看的邮件文件夹。", "前往设置") {
                startActivity(Intent(this, MainActivity::class.java))
            }
            folders.isEmpty() -> state(R.drawable.mail_folder, "选择你的文件夹", "只同步你关心的邮件。已读标记保留在本机，不会更改 Outlook。", "选择文件夹", ::openFolderPicker)
            pool.isEmpty() -> state(R.drawable.mail_refresh, "还没有缓存邮件", "同步所选文件夹后，即可离线阅读。", "立即同步", ::triggerMailRefresh)
            else -> state(if (query.isBlank()) R.drawable.mail_read else R.drawable.mail_search,
                if (unreadOnly && query.isBlank()) "没有未读邮件" else "没有匹配的邮件",
                "试试其他文件夹或清除当前筛选。", "查看全部邮件") {
                selectedFolderId = null
                unreadOnly = false
                search.findViewById<EditText>(R.id.mail_query).text.clear()
                hideKeyboard()
                renderHeader()
                renderList(reset = true)
            }
        }
    }

    private fun openThread(thread: MailThread) {
        hideKeyboard()
        val target = thread.messages.firstOrNull { !MailPolicy.isEffectivelyRead(it, readState) } ?: thread.latest
        startActivity(Intent(this, MailDetailActivity::class.java)
            .putExtra(MailDetailActivity.EXTRA_MESSAGE_ID, target.id)
            .putExtra(MailDetailActivity.EXTRA_THREAD_MODE, groupByConversation))
    }

    private inner class InboxAdapter : BaseAdapter() {
        private var rows = emptyList<MailThread>()
        private var zone = ZoneId.systemDefault()
        private var dates = emptyList<String>()

        fun replace(items: List<MailThread>) {
            rows = items
            zone = ZoneId.systemDefault()
            val today = LocalDate.now(zone)
            dates = items.map { MailPresentation.dateLabel(it.latest.receivedMillis, today, zone) }
            notifyDataSetChanged()
        }
        override fun getCount() = rows.size
        override fun getItem(position: Int) = rows[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val holder = convertView?.tag as? MailRow ?: MailRow()
            val date = dates[position]
            holder.bind(rows[position], zone, date.takeIf { it != dates.getOrNull(position - 1) })
            return holder.root
        }
    }

    private fun highlight(value: String): CharSequence {
        val needle = query.trim()
        if (needle.isEmpty()) return value
        val start = value.indexOf(needle, ignoreCase = true)
        if (start < 0) return value
        return SpannableString(value).apply {
            setSpan(BackgroundColorSpan(selectedBg), start, start + needle.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    private inner class MailRow {
        val root = column().apply { tag = this@MailRow }
        private val date = label("", 13f, secondary, true)
        private val divider = line()
        private val dot = View(this@MailActivity).apply { background = shape(accent, 4) }
        private val avatar = label("", 15f, ink, true).apply { gravity = Gravity.CENTER }
        private val sender = label("", 16f)
        private val count = label("", 12f, secondary, true).apply { background = shape(wash, 7); pad(6, 1) }
        private val stamp = label("", 12f, muted)
        private val subject = label("", 15f)
        private val preview = label("", 14f, muted)
        private val folder = label("", 12f, muted)
        private val priority = symbol(R.drawable.mail_priority, danger, 16)
        private val flag = symbol(R.drawable.mail_flag, danger, 16)
        private val clip = symbol(R.drawable.mail_clip, secondary, 16)

        init {
            root.addView(date.apply { pad(18, 6); setBackgroundColor(wash) })
            root.addView(divider, LayoutParams(MATCH_PARENT, dp(1)).apply { marginStart = dp(72) })
            val content = row().apply {
                gravity = Gravity.TOP
                setPadding(0, dp(13), dp(18), dp(13))
            }
            content.addView(dot, LayoutParams(dp(7), dp(7)).apply {
                setMargins(dp(7), dp(17), dp(6), 0)
            })
            content.addView(avatar, dp(40), dp(40))
            val body = column().apply { setPadding(dp(12), 0, 0, 0) }
            body.addView(row().apply {
                addView(sender, fillWidth())
                addView(count)
                stamp.setPadding(dp(10), 0, 0, 0)
                addView(stamp)
            })
            body.addView(row().apply {
                pad(0, 2)
                addView(subject, fillWidth())
                for (icon in listOf(priority, flag, clip)) {
                    (icon.layoutParams as LayoutParams).marginStart = dp(5)
                    addView(icon)
                }
            })
            body.addView(preview)
            body.addView(folder.apply {
                val icon = requireNotNull(getDrawable(R.drawable.mail_folder)).mutate()
                icon.setTint(muted)
                icon.setBounds(0, 0, dp(14), dp(14))
                setCompoundDrawablesRelative(icon, null, null, null)
                compoundDrawablePadding = dp(5)
                setPadding(0, dp(6), 0, 0)
            })
            content.addView(body, fillWidth())
            root.addView(content)
        }

        fun bind(thread: MailThread, zone: ZoneId, section: String?) {
            val msg = thread.latest
            val unread = !thread.isRead
            date.isVisible = section != null
            date.text = section
            divider.isVisible = section == null
            dot.visibility = if (unread) View.VISIBLE else View.INVISIBLE
            val (bg, fg) = MailPresentation.avatarColors(msg.fromName, night)
            avatar.background = shape(bg.toColorInt(), 20)
            avatar.setTextColor(fg.toColorInt())
            avatar.text = MailPresentation.initials(msg.fromName)
            avatar.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            // Match the first visible name to the latest sender's avatar, even when names are truncated.
            sender.text = highlight(MailPolicy.participantsLabel(thread.copy(messages = thread.messages.asReversed())))
            sender.setTypeface(null, if (unread) Typeface.BOLD else Typeface.NORMAL)
            sender.contentDescription = if (unread) "未读，${sender.text}" else sender.text
            count.isVisible = thread.messages.size > 1
            count.text = if (thread.unreadCount in 1 until thread.messages.size)
                "${thread.unreadCount}/${thread.messages.size}" else thread.messages.size.toString()
            count.contentDescription = "对话共 ${thread.messages.size} 封，${thread.unreadCount} 封未读"
            stamp.text = MailPresentation.time(msg.receivedMillis, zone)
            stamp.setTextColor(if (unread) accent else muted)
            subject.text = highlight(msg.subject.ifBlank { "（无主题）" })
            subject.setTextColor(if (unread) ink else secondary)
            subject.setTypeface(null, if (unread) Typeface.BOLD else Typeface.NORMAL)
            preview.text = highlight(msg.bodyPreview.trim())
            preview.isVisible = preview.text.isNotEmpty()
            priority.isVisible = thread.isHighImportance
            priority.contentDescription = "重要"
            flag.isVisible = thread.isFlagged
            flag.contentDescription = "已标记"
            clip.isVisible = thread.hasAttachments
            clip.contentDescription = "有附件"
            folder.isVisible = selectedFolderId == null && folders.size > 1
            if (folder.isVisible) folder.text = thread.folderIds.mapNotNull(folderLabels::get).joinToString("  ·  ")
        }
    }

    private fun showFolderOrderDialog(folder: CachedMailFolder) {
        val list = folders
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
        val newPos = next.indexOfFirst { it.id == movedId }
        if (newPos >= 0) toast("已调整到第 ${newPos + 1} 位")
    }

    private fun showThreadQuickMenu(thread: MailThread) {
        val ids = thread.messages.map { it.id }
        val latest = thread.latest
        val countSuffix = if (ids.size > 1) "（对话共 ${ids.size} 封）" else ""
        val actions = ArrayList<Pair<String, () -> Unit>>()
        if (thread.isRead) {
            actions += "标为未读（仅本机）" to {
                readState = MailStore.updateReadState(applicationContext) { MailPolicy.markUnread(it, listOf(latest.id)) }
                store.mailReadStateUpdatedAt = System.currentTimeMillis()
            }
        } else {
            actions += "标为已读$countSuffix · 仅本机" to {
                readState = MailStore.updateReadState(applicationContext) { MailPolicy.markRead(it, ids) }
                store.mailReadStateUpdatedAt = System.currentTimeMillis()
                if (MailPolicy.unreadCount(pool, readState) == 0) MailNotifier.clear(applicationContext)
            }
        }
        if (latest.webLink.isNotBlank()) {
            actions += "在网页版 Outlook 打开" to {
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, latest.webLink.toUri())) }
                    .onFailure { toast("无法打开链接") }
            }
        }
        actions += "复制邮件主题" to {
            val cm = getSystemService(ClipboardManager::class.java)
            cm.setPrimaryClip(ClipData.newPlainText("subject", latest.subject))
            toast("已复制主题")
        }
        AlertDialog.Builder(this)
            .setTitle(latest.subject)
            .setItems(actions.map { it.first }.toTypedArray()) { _, which -> actions[which].second() }
            .show()
    }

    private fun markVisibleAllRead() {
        val visiblePool = pool
        val unreadIds = MailPolicy.filterMessages(
            messages = visiblePool,
            readState = readState,
            folderId = selectedFolderId,
            unreadOnly = true,
            query = query,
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
}
