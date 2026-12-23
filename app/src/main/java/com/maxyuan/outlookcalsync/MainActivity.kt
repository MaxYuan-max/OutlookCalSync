package com.maxyuan.outlookcalsync

import android.Manifest
import android.app.Activity
import android.app.TimePickerDialog
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private lateinit var store: SecureStore
    private lateinit var tenant: EditText
    private lateinit var client: EditText
    private lateinit var token: EditText
    private lateinit var status: TextView
    private lateinit var intervalSpinner: Spinner
    private lateinit var reminderModeSpinner: Spinner
    private lateinit var testVibrateButton: Button
    private lateinit var exactAlarmButton: Button
    private lateinit var overlayPermissionButton: Button
    private lateinit var peopleWatchButton: Button
    private lateinit var outlookMailButton: Button
    private lateinit var mailNotifyCheck: CheckBox
    private lateinit var windows: EditText

    private val reminderModes = listOf(
        ReminderMode.SYSTEM_DEFAULT,
        ReminderMode.COLOROS_RING,
        ReminderMode.SYSTEM_SILENT_ALARM,
    )

    private val intervals = listOf(
        AutoSyncPolicy.NONE to "无（仅手动同步）",
        15 to "15 分钟", 30 to "30 分钟", 60 to "1 小时",
        120 to "2 小时", 360 to "6 小时", 720 to "12 小时", 1440 to "24 小时",
    )

    // SharedPreferences 只保留弱引用, 必须用成员变量持有, 否则会被回收后不再回调
    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key in setOf(
                "last", "auto", "interval", "calSelected", "calKnown",
                "lastSyncAttemptMillis", "nextSyncAlarmMillis", "secondaryCacheUpdatedAt",
                "mailCacheUpdatedAt", "mailReadStateUpdatedAt", "lastMailResult", "mailSelectedFolders",
                "eveningReminder", "eveningReminderMinute", "reminderMode",
                "upcomingReminders", "pendingSnooze", "armedClockReminders",
            )
        ) {
            runOnUiThread { refreshStatus() }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = SecureStore(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 40, 40, 40)
        }
        fun label(t: String) = TextView(this).apply { text = t; setPadding(0, 24, 0, 4) }
        fun field(hint: String, value: String, secret: Boolean = false) = EditText(this).apply {
            this.hint = hint
            setText(value)
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or
                (if (secret) InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_TEXT_VARIATION_URI)
        }
        fun button(t: String, onClick: () -> Unit) = Button(this).apply {
            text = t; setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        tenant = field("Tenant ID", store.tenantId)
        client = field("Client ID (必须是签发该 refresh token 的应用)", store.clientId)
        token = field(if (store.refreshToken.isEmpty()) "Refresh token" else "已保存 (留空则不修改)", "", secret = true)
        status = TextView(this).apply { setPadding(0, 24, 0, 0); setTextIsSelectable(true) }
        intervalSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                intervals.map { it.second })
            val activeMinutes = AutoSyncPolicy.activeIntervalMinutes(store.autoSync, store.intervalMinutes)
            setSelection(intervals.indexOfFirst { it.first == activeMinutes }.takeIf { it >= 0 } ?: 0)
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    val minutes = intervals[pos].first
                    val active = AutoSyncPolicy.activeIntervalMinutes(store.autoSync, store.intervalMinutes)
                    if (minutes == active) return
                    SyncWorker.setInterval(this@MainActivity, minutes)
                    toast(if (minutes == AutoSyncPolicy.NONE) "已关闭自动同步，仅手动同步" else "间隔已改为 ${intervals[pos].second}")
                    updateReminderModeControls()
                    refreshStatus()
                }
                override fun onNothingSelected(p: AdapterView<*>?) {}
            }
        }

        root.addView(TextView(this).apply {
            text = "Outlook → 系统日历"; textSize = 20f; gravity = Gravity.START
        })
        peopleWatchButton = button("查看 People Watch 日程") {
            startActivity(Intent(this, PeopleWatchActivity::class.java))
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).topMargin = 20
        }
        outlookMailButton = button("查看 Outlook 邮件") {
            startActivity(Intent(this, MailActivity::class.java))
        }
        root.addView(peopleWatchButton)
        root.addView(outlookMailButton)
        root.addView(label("Tenant ID")); root.addView(tenant)
        root.addView(label("Client ID")); root.addView(client)
        root.addView(label("Refresh token (加密保存在本机)")); root.addView(token)
        root.addView(button("从剪贴板粘贴 refresh token") { pasteToken() })
        root.addView(label("自动同步间隔（选“无”关闭；定时同步最短 15 分钟）")); root.addView(intervalSpinner)

        val reminderTime = Button(this).apply {
            text = reminderTimeLabel()
            isEnabled = store.eveningReminderEnabled
            setOnClickListener {
                val time = EveningReminderPolicy.timeFor(store.eveningReminderMinute)
                TimePickerDialog(this@MainActivity, { _, hour, minute ->
                    store.eveningReminderMinute = hour * 60 + minute
                    text = reminderTimeLabel()
                    EveningReminder.schedule(this@MainActivity, store)
                }, time.hour, time.minute, true).show()
            }
        }
        root.addView(CheckBox(this).apply {
            text = "前一晚提醒次日 12:00 前的主日历已同步日程"
            isChecked = store.eveningReminderEnabled
            setOnCheckedChangeListener { _, checked ->
                store.eveningReminderEnabled = checked
                reminderTime.isEnabled = checked
                EveningReminder.schedule(this@MainActivity, store)
            }
        })
        root.addView(reminderTime)
        root.addView(button("立即测试次日预告") { testEveningReminder() })

        root.addView(label("会议提醒方式（仅对主日历生效，切换后下次同步生效）"))
        testVibrateButton = button("立即测试系统静音闹钟（1 分钟后响）") { testVibrateAlert() }
        exactAlarmButton = button("授予精准闹钟权限（确保锁屏准时同步和提醒）") { requestExactAlarmPermission() }
        overlayPermissionButton = button("授予悬浮窗权限（确保后台自动设静音闹钟）") { requestOverlayPermission() }
        reminderModeSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                reminderModes.map { it.label },
            )
            val currentIdx = reminderModes.indexOf(store.reminderMode).takeIf { it >= 0 } ?: 1
            setSelection(currentIdx)
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    val chosen = reminderModes[pos]
                    if (chosen == store.reminderMode) return
                    store.reminderMode = chosen
                    MeetingReminderScheduler.scheduleNext(this@MainActivity, store)
                    MeetingReminderScheduler.preArmIfUnlocked(this@MainActivity, store)
                    updateReminderModeControls()
                    refreshStatus()
                    if (chosen == ReminderMode.SYSTEM_SILENT_ALARM) {
                        toast("已切为系统静音闹钟（手表原生强震），请点一次同步以关闭系统日历旧提醒")
                    } else {
                        toast("提醒方式已改为 ${chosen.label}（下次同步生效）")
                    }
                }
                override fun onNothingSelected(p: AdapterView<*>?) {}
            }
        }
        root.addView(reminderModeSpinner)
        root.addView(exactAlarmButton)
        root.addView(overlayPermissionButton)
        root.addView(testVibrateButton)
        updateReminderModeControls()
        root.addView(CheckBox(this).apply {
            text = "在各来源日历内按 Outlook 分类细分（下次同步生效）"
            isChecked = store.splitByCategory
            setOnCheckedChangeListener { _, c -> store.splitByCategory = c }
        })

        root.addView(label("过滤（仅对主日历生效；命中的事件不写入手机日历，已写入的会在下次同步时删除）"))
        root.addView(CheckBox(this).apply {
            text = "跳过我已拒绝的会议"; isChecked = store.skipDeclined
            setOnCheckedChangeListener { _, c -> store.skipDeclined = c }
        })
        root.addView(CheckBox(this).apply {
            text = "跳过状态为\"外出\"的事件"; isChecked = store.skipOof
            setOnCheckedChangeListener { _, c -> store.skipOof = c }
        })
        root.addView(CheckBox(this).apply {
            text = "跳过状态为\"空闲\"的事件"; isChecked = store.skipFree
            setOnCheckedChangeListener { _, c -> store.skipFree = c }
        })
        root.addView(label("仅跳过在这些时间段开始、且不为“忙”的事件。每行一个，如 12:00-13:00；按手机本地时区，全天事件不受影响。"))
        windows = EditText(this).apply {
            hint = "12:00-13:00\n22:00-07:00"
            setText(store.skipWindowsText)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 2
        }
        root.addView(windows)
        root.addView(button("选择同步的日历…") {
            openCalendarPicker()
        })
        root.addView(button("选择同步的邮件文件夹…") {
            openMailFolderPicker()
        })
        mailNotifyCheck = CheckBox(this).apply {
            text = "新邮件提醒（仅所选文件夹，通知栏可直接标为已读）"
            isChecked = store.mailNotifyEnabled
            setOnCheckedChangeListener { _, checked -> store.mailNotifyEnabled = checked }
        }
        root.addView(mailNotifyCheck)
        root.addView(button("保存并立即同步") { saveAndSync() })
        root.addView(button("允许后台运行 (忽略电池优化)") { requestBatteryExemption() })
        root.addView(button("开启自启动 (防 ColorOS 杀后台后停摆)") { openAutoStartSettings() })
        root.addView(button("停止自动同步") {
            SyncWorker.cancel(this)
            intervalSpinner.setSelection(0)
            updateReminderModeControls()
            refreshStatus()
            toast("已停止自动同步")
        })
        root.addView(status)

        val scroll = ScrollView(this).apply {
            clipToPadding = false
            isFillViewport = true
            addView(root)
        }
        setContentView(scroll)
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
        ensurePermissions()
        SyncWorker.ensureScheduled(this)
        EveningReminder.schedule(this, store)
        MeetingReminderScheduler.scheduleNext(this, store)
        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        store.listen(prefsListener)
        SyncWorker.ensureScheduled(this)
        updateReminderModeControls()
        MeetingReminderScheduler.scheduleNext(this, store)
        MeetingReminderScheduler.preArmIfUnlocked(this, store)
        refreshStatus()
    }

    override fun onPause() {
        store.unlisten(prefsListener)
        super.onPause()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        EveningReminder.schedule(this, store)
        refreshStatus()
    }

    private fun saveCredentialsFromInputs(): Boolean {
        store.tenantId = tenant.text.toString()
        store.clientId = client.text.toString()
        val t = token.text.toString().trim()
        if (t.isNotEmpty()) { store.refreshToken = t; token.setText("") }
        GraphClient.clearTokenCache()
        return store.tenantId.isNotEmpty() && store.clientId.isNotEmpty() && store.refreshToken.isNotEmpty()
    }

    private fun openCalendarPicker() {
        if (!saveCredentialsFromInputs()) {
            toast("请先填完整 Tenant ID / Client ID / Refresh token")
            return
        }
        startActivity(Intent(this, CalendarPickerActivity::class.java))
    }

    private fun openMailFolderPicker() {
        if (!saveCredentialsFromInputs()) {
            toast("请先填完整 Tenant ID / Client ID / Refresh token")
            return
        }
        startActivity(Intent(this, MailFolderPickerActivity::class.java))
    }

    private fun updateReminderModeControls() {
        val silentAlarm = store.reminderMode == ReminderMode.SYSTEM_SILENT_ALARM
        val needsExact = silentAlarm || AutoSyncPolicy.activeIntervalMinutes(store.autoSync, store.intervalMinutes) != AutoSyncPolicy.NONE
        testVibrateButton.visibility = if (silentAlarm) View.VISIBLE else View.GONE
        exactAlarmButton.visibility =
            if (needsExact && !MeetingReminderScheduler.canScheduleExactAlarms(this)) View.VISIBLE else View.GONE
        overlayPermissionButton.visibility =
            if (silentAlarm && !MeetingReminderScheduler.canTriggerBackgroundAlarm(this)) View.VISIBLE else View.GONE
    }

    private fun requestExactAlarmPermission() {
        if (Build.VERSION.SDK_INT < 31 || MeetingReminderScheduler.canScheduleExactAlarms(this)) {
            toast("已具备精准闹钟权限")
            updateReminderModeControls()
            return
        }
        startActivity(
            Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM)
                .setData(Uri.parse("package:$packageName")),
        )
    }

    private fun requestOverlayPermission() {
        if (MeetingReminderScheduler.canTriggerBackgroundAlarm(this)) {
            toast("已具备悬浮窗权限")
            updateReminderModeControls()
            return
        }
        startActivity(
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
                .setData(Uri.parse("package:$packageName")),
        )
    }

    private fun testVibrateAlert() {
        val notifOk = Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (!notifOk) {
            ensurePermissions()
            toast("请先授予通知权限")
            return
        }
        toast(MeetingReminderScheduler.triggerTest(this))
    }

    private fun testEveningReminder() {
        if (!hasCalendarPermission()) {
            ensurePermissions()
            toast("请先授予日历权限")
            return
        }
        val notifOk = Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (!notifOk) {
            ensurePermissions()
            toast("请先授予通知权限")
            return
        }
        val app = applicationContext
        thread(name = "test-morning-digest") {
            val zone = ZoneId.systemDefault()
            val window = MorningWindow(LocalDate.now(zone).plusDays(1), zone)
            val result = runCatching {
                loadMorningDigest(app.contentResolver, window, SecureStore(app).selectedCalendarIds)
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val events = result.getOrElse {
                    toast("读取日程失败: ${it.message}")
                    return@runOnUiThread
                }
                if (EveningReminder.show(app, window, events, isTest = true)) {
                    toast(
                        if (events.isEmpty()) "明天中午前暂无日程，已发一条测试预览通知"
                        else "已发送次日预告通知（共 ${events.size} 项）",
                    )
                } else {
                    toast("系统通知未开启，无法发送")
                }
            }
        }
    }

    private fun pasteToken() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim().orEmpty()
        if (text.isEmpty()) toast("剪贴板为空") else { token.setText(text); toast("已粘贴 (${text.length} 字符)") }
    }

    private fun saveAndSync() {
        if (!hasCalendarPermission()) { ensurePermissions(); toast("请先授予日历权限"); return }
        val bad = windows.text.toString().lines().filter { it.isNotBlank() && DailyWindow.parse(it) == null }
        if (bad.isNotEmpty()) { toast("时间段格式不对: ${bad.first().trim()} (应为 12:00-13:00)"); return }
        store.skipWindowsText = windows.text.toString().trim()
        if (!saveCredentialsFromInputs()) {
            toast("三项都要填"); return
        }
        store.lastResult = "已提交同步请求, 等待执行…"
        SyncWorker.setInterval(this, intervals[intervalSpinner.selectedItemPosition].first)
        SyncWorker.syncNow(this)
        toast("已保存, 正在同步…")
    }

    private fun hasCalendarPermission() =
        checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.WRITE_CALENDAR) == PackageManager.PERMISSION_GRANTED

    private fun ensurePermissions() {
        val need = mutableListOf<String>()
        if (!hasCalendarPermission()) need += listOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            need += Manifest.permission.POST_NOTIFICATIONS
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 1)
    }

    private fun requestBatteryExemption() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) { toast("已经允许"); return }
        startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
            .setData(Uri.parse("package:$packageName")))
    }

    private fun openAutoStartSettings() {
        val candidates = listOf(
            Intent("com.oplus.battery.permission.startup.StartupAppListActivity")
                .setComponent(ComponentName("com.oplus.battery", "com.oplus.startupapp.view.StartupAppListActivity")),
            Intent().setComponent(ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity")),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).setData(Uri.parse("package:$packageName")),
        )
        for (intent in candidates) {
            if (runCatching { startActivity(intent) }.isSuccess) return
        }
        toast("请在系统设置 → 应用管理 → Outlook Cal Sync 中开启自启动")
    }

    private fun refreshStatus() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val pwSnap = SecondaryCalendarStore.load(applicationContext)
        val pwTodayCount = PeopleWatchTimeline.eventsOnDate(
            pwSnap.events, LocalDate.now(ZoneId.systemDefault()), ZoneId.systemDefault(),
        ).size
        peopleWatchButton.text = if (pwSnap.events.isEmpty()) {
            "查看 People Watch 日程（不写入系统日历）"
        } else {
            "查看 People Watch 日程（今日 $pwTodayCount 条 / 共缓存 ${pwSnap.events.size} 条）"
        }
        val mailSnap = MailStore.loadSnapshot(applicationContext)
        val mailRead = MailStore.loadReadState(applicationContext)
        val mailUnread = MailPolicy.unreadCount(mailSnap.messages, mailRead)
        val mailFolderCount = store.selectedMailFolders.size
        outlookMailButton.text = when {
            mailFolderCount == 0 && mailSnap.messages.isEmpty() -> "查看 Outlook 邮件（点此选择文件夹）"
            mailUnread > 0 -> "查看 Outlook 邮件（$mailUnread 封未读 / 共缓存 ${mailSnap.messages.size} 封）"
            else -> "查看 Outlook 邮件（已全读 / 共缓存 ${mailSnap.messages.size} 封）"
        }
        if (mailNotifyCheck.isChecked != store.mailNotifyEnabled) {
            mailNotifyCheck.isChecked = store.mailNotifyEnabled
        }
        status.text = buildString {
            appendLine("日历权限: ${if (hasCalendarPermission()) "已授权" else "未授权"}")
            appendLine("电池优化: ${if (pm.isIgnoringBatteryOptimizations(packageName)) "已忽略" else "未忽略(后台可能被杀)"}")
            val notifOk = Build.VERSION.SDK_INT < 33 ||
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            appendLine("失败通知: ${if (notifOk) "可用" else "未授权(同步失败时你收不到提醒, 请在系统设置里允许通知)"}")
            appendLine("Refresh token: ${if (store.refreshToken.isEmpty()) "未设置" else "已保存"}")
            val activeMinutes = AutoSyncPolicy.activeIntervalMinutes(store.autoSync, store.intervalMinutes)
            appendLine("自动同步: ${if (activeMinutes != AutoSyncPolicy.NONE) "开启, 每 ${intervalLabel(activeMinutes)} (精准闹钟唤醒)" else "无（仅手动同步）"}")
            if (activeMinutes != AutoSyncPolicy.NONE) {
                val nextSync = store.nextSyncAlarmMillis
                val nextSyncText = if (nextSync > 0L) formatDateTime(nextSync) else "待安排"
                appendLine("下次自动同步: $nextSyncText")
            }
            val needsExact = activeMinutes != AutoSyncPolicy.NONE || store.reminderMode == ReminderMode.SYSTEM_SILENT_ALARM
            if (needsExact) {
                val exactOk = MeetingReminderScheduler.canScheduleExactAlarms(this@MainActivity)
                appendLine("精准闹钟: ${if (exactOk) "已授权" else "未授权(省电时可能延迟，请点上方按钮授权)"}")
            }
            val selectedCount = store.selectedCalendarIds.size
            val knownCount = store.knownCalendarIds.size
            appendLine("同步日历: ${if (knownCount > 0) "已选 $selectedCount / $knownCount 个" else "首次同步时自动选择"}")
            appendLine(
                "同步邮件目录: " + if (mailFolderCount > 0) {
                    "已选 $mailFolderCount 个（缓存 ${mailSnap.messages.size} 封，未读 $mailUnread 封）"
                } else {
                    "未启用（点上方「选择同步的邮件文件夹…」开启）"
                },
            )
            val reminderText = if (store.eveningReminderEnabled) {
                "开启, 每晚 ${EveningReminderPolicy.formatTime(EveningReminderPolicy.timeFor(store.eveningReminderMinute))}"
            } else "关闭"
            appendLine("次日预告: $reminderText")
            appendLine("会议提醒: ${store.reminderMode.label}")
            if (store.reminderMode == ReminderMode.SYSTEM_SILENT_ALARM) {
                val overlayOk = MeetingReminderScheduler.canTriggerBackgroundAlarm(this@MainActivity)
                appendLine("后台设闹钟(悬浮窗): ${if (overlayOk) "已授权" else "未授权(未授权时后台将回退为手机持续震动)"}")
                val summary = MeetingReminderScheduler.preArmSummary(store)
                val preArmText = if (summary.armedBatches == 0 && summary.pendingBatches == 0) {
                    "未来 18 小时暂无会议"
                } else {
                    "已预写 ${summary.armedBatches} 个，待解锁预写 ${summary.pendingBatches} 个"
                }
                appendLine("系统闹钟预写(18h): $preArmText")
                val next = MeetingReminderScheduler.nextPlannedAlert(store)
                val nextText = if (next == null) "暂无即将到来的会议提醒" else {
                    val t = MeetingReminderScheduler.formatLocalTime(next.fireAtMillis)
                    val firstTitle = next.items.first().title
                    val suffix = if (next.items.size > 1) " 等 ${next.items.size} 个" else ""
                    val armedTag = if (next is NextAlert.Scheduled &&
                        MeetingReminderPolicy.isBatchArmed(next.items, store.armedClockReminderIds)
                    ) " [已预写]" else ""
                    "$t ($firstTitle$suffix)$armedTag"
                }
                appendLine("下次闹钟提醒: $nextText")
            }
            appendLine()
            appendLine("上次同步: ${store.lastResult.ifEmpty { "(尚未运行)" }}")
            if (store.lastMailResult.isNotEmpty()) {
                append("上次邮件同步: ${store.lastMailResult}")
            }
        }
    }

    private fun formatDateTime(millis: Long): String = Instant.ofEpochMilli(millis)
        .atZone(ZoneId.systemDefault())
        .format(DateTimeFormatter.ofPattern("MM-dd HH:mm", Locale.ROOT))

    private fun intervalLabel(minutes: Int) = intervals.firstOrNull { it.first == minutes }?.second ?: "$minutes 分钟"

    private fun reminderTimeLabel(): String {
        val time = EveningReminderPolicy.timeFor(store.eveningReminderMinute)
        return "提醒时间：${EveningReminderPolicy.formatTime(time)}"
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
