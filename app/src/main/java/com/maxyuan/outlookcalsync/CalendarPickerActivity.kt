package com.maxyuan.outlookcalsync

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.runBlocking
import kotlin.concurrent.thread

/** 勾选要同步的 Outlook 日历。进入时重新拉取日历列表, 选择立即保存。 */
class CalendarPickerActivity : Activity() {
    private lateinit var list: LinearLayout
    private lateinit var status: TextView
    private lateinit var retryButton: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 40, 40, 40)
        }
        root.addView(TextView(this).apply {
            text = "选择同步的日历"; textSize = 20f; gravity = Gravity.START
        })
        root.addView(TextView(this).apply {
            text = "默认勾选你自己的日历，别人共享给你的不会自动勾选。主日历写入系统日历；非主日历（如 People Watch）仅缓存在 App 内，可通过 People Watch 独立入口或桌面小组件查看。"
            setPadding(0, 8, 0, 8)
        })
        status = TextView(this).apply { setPadding(0, 4, 0, 4) }
        retryButton = Button(this).apply {
            text = "重试加载"
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            setOnClickListener { load() }
        }
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val cleanupButton = Button(this).apply {
            text = "清理未勾选日历的本地副本…"
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            setOnClickListener { confirmCleanupUnselected() }
        }

        root.addView(status)
        root.addView(retryButton)
        root.addView(list)
        root.addView(cleanupButton)

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(root)
        }
        setContentView(scroll)
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
        load()
    }

    private fun load() {
        status.text = "加载中…"
        retryButton.visibility = View.GONE
        list.removeAllViews()
        val app = applicationContext
        thread(name = "load-calendars") {
            val result = runCatching {
                runBlocking {
                    SyncWorker.withSyncLock {
                        val store = SecureStore(app)
                        val client = GraphClient(store)
                        val token = client.accessToken()
                        val cals = client.fetchCalendars(token)
                        val sel = SyncWorker.resolveAndSaveSelection(store, cals)
                        cals to sel.selectedIds
                    }
                }
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.onSuccess { (cals, selected) -> render(cals, selected) }
                result.onFailure {
                    status.text = "加载失败: ${it.message}"
                    retryButton.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun render(calendars: List<OutlookCalendar>, selected: Set<String>) {
        list.removeAllViews()
        retryButton.visibility = View.GONE
        if (calendars.isEmpty()) {
            status.text = "账号下没有可访问的日历"
            return
        }
        status.text = "已选择 ${selected.size} / ${calendars.size} 个日历"
        val sorted = calendars.sortedWith(
            compareByDescending<OutlookCalendar> { it.isDefault }.thenBy { it.displayName }
        )
        for (cal in sorted) {
            list.addView(CheckBox(this).apply {
                isChecked = cal.id in selected
                text = buildString {
                    append(cal.displayName)
                    if (cal.isDefault) append(" · 默认")
                    if (cal.ownerAddress.isNotEmpty()) append("\n${cal.ownerAddress}")
                    if (!cal.canEdit) append("\n只读（别人共享的）")
                }
                setPadding(0, 20, 0, 20)
                setOnCheckedChangeListener { _, checked ->
                    val cur = SyncWorker.updateSelectedCalendar(SecureStore(applicationContext), cal.id, checked)
                    status.text = "已选择 ${cur.size} / ${calendars.size} 个日历"
                }
            })
        }
    }

    private fun confirmCleanupUnselected() {
        val granted = checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.WRITE_CALENDAR) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            Toast.makeText(this, "请先授予日历权限", Toast.LENGTH_SHORT).show()
            return
        }
        val app = applicationContext
        thread(name = "find-unselected-calendars") {
            val result = runCatching {
                val store = SecureStore(app)
                CalendarWriter(app, store).findUnselectedCalendars(store.selectedCalendarIds)
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val stale = result.getOrElse {
                    Toast.makeText(this, "检查失败: ${it.message}", Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                if (stale.isEmpty()) {
                    Toast.makeText(this, "没有需要清理的未勾选本地日历", Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                val names = stale.joinToString("\n") { "· ${it.displayName.ifBlank { it.name }}" }
                AlertDialog.Builder(this)
                    .setTitle("清理未勾选日历的本地副本")
                    .setMessage("将从手机删除以下本地日历及其事件（不影响 Outlook 原数据）：\n\n$names")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("删除") { _, _ -> deleteStaleCalendars(stale.map { it.id }) }
                    .show()
            }
        }
    }

    private fun deleteStaleCalendars(ids: List<Long>) {
        val app = applicationContext
        thread(name = "delete-unselected-calendars") {
            val result = runCatching {
                runBlocking {
                    SyncWorker.withSyncLock {
                        CalendarWriter(app, SecureStore(app)).deleteCalendars(ids)
                    }
                }
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val msg = result.fold(
                    onSuccess = { "已清理 $it 个本地日历" },
                    onFailure = { "清理失败: ${it.message}" },
                )
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }
}
