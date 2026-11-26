package com.maxyuan.outlookcalsync

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.media.AudioAttributes
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal object MeetingReminderScheduler {
    const val ACTION_FIRE_ALERT = "com.maxyuan.outlookcalsync.MEETING_ALERT_FIRE"
    const val ACTION_DISMISS_WAITING = "com.maxyuan.outlookcalsync.MEETING_ALERT_DISMISS_WAITING"
    const val EXTRA_ITEMS_JSON = "items_json"
    const val EXTRA_FIRE_AT = "fire_at_millis"
    const val EXTRA_AUTO_COUNT = "auto_count"
    const val EXTRA_IS_TEST = "is_test"
    const val EXTRA_FROM_SNOOZE = "from_snooze"

    const val CHANNEL_ALERT = "outlook_meeting_vibrate_alert"
    const val CHANNEL_WAITING = "outlook_meeting_vibrate_waiting"
    const val CHANNEL_FGS_HOLD = "outlook_meeting_vibrate_fgs"
    const val ALERT_NOTIFICATION_ID = 1003
    const val WAITING_NOTIFICATION_ID = 1004
    const val FGS_NOTIFICATION_ID = 1005
    private const val ALARM_REQUEST = 1250
    private const val CLOCK_ACTIVITY_REQUEST = 1260
    private val clockFormat = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)

    fun canScheduleExactAlarms(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 31) return true
        val am = context.getSystemService(AlarmManager::class.java) ?: return false
        return am.canScheduleExactAlarms()
    }

    fun canTriggerBackgroundAlarm(context: Context): Boolean = Settings.canDrawOverlays(context)

    fun ensureChannels(context: Context): NotificationManager? {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return null
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ALERT, "会议持续震动提醒", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "会议提醒时在通知栏和手表推送，并持续震动（不出声）"
                setSound(null, null)
                enableVibration(false)
                setBypassDnd(true)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                setShowBadge(true)
            },
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_WAITING, "会议延后再提醒状态", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "显示 5 分钟后将再次震动提醒的会议，可随时提前关闭"
                setSound(null, null)
                enableVibration(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                setShowBadge(false)
            },
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_FGS_HOLD, "震动提醒后台保活", NotificationManager.IMPORTANCE_MIN).apply {
                description = "仅在 60 秒震动期间保持后台运行，震动结束后自动消失"
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            },
        )
        return nm
    }

    fun updateFromSync(context: Context, events: List<OutlookEvent>, store: SecureStore = SecureStore(context)) {
        val now = System.currentTimeMillis()
        val upcoming = MeetingReminderPolicy.fromSyncedEvents(events, now)
        store.upcomingRemindersJson = MeetingReminderPolicy.encodeItems(upcoming)
        store.dismissedReminderKeys = MeetingReminderPolicy.pruneDismissed(store.dismissedReminderKeys, upcoming)
        scheduleNext(context, store)
    }

    fun nextPlannedAlert(store: SecureStore, nowMillis: Long = System.currentTimeMillis()): NextAlert? {
        if (store.reminderMode != ReminderMode.SYSTEM_SILENT_ALARM) return null
        val upcoming = MeetingReminderPolicy.decodeItems(store.upcomingRemindersJson)
        val snooze = MeetingReminderPolicy.decodeSnooze(store.pendingSnoozeJson)
        return MeetingReminderPolicy.nextAlert(upcoming, store.dismissedReminderKeys, snooze, nowMillis)
    }

    fun scheduleNext(context: Context, store: SecureStore = SecureStore(context)) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        val baseIntent = Intent(context, MeetingReminderReceiver::class.java).setAction(ACTION_FIRE_ALERT)
        PendingIntent.getBroadcast(
            context, ALARM_REQUEST, baseIntent, PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
        )?.let { am.cancel(it); it.cancel() }
        PendingIntent.getActivity(
            context, CLOCK_ACTIVITY_REQUEST, Intent(AlarmClock.ACTION_SET_ALARM),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
        )?.let { am.cancel(it); it.cancel() }

        if (store.reminderMode != ReminderMode.SYSTEM_SILENT_ALARM) {
            store.pendingSnoozeJson = ""
            cancelWaitingNotification(context)
            context.stopService(Intent(context, MeetingAlertService::class.java))
            return
        }

        ensureChannels(context)
        val now = System.currentTimeMillis()
        val next = nextPlannedAlert(store, now) ?: return
        val wakeAt = if (next is NextAlert.Scheduled) {
            MeetingReminderPolicy.scheduleWakeAt(next.fireAtMillis, now)
        } else {
            next.fireAtMillis
        }

        val intent = Intent(context, MeetingReminderReceiver::class.java).apply {
            action = ACTION_FIRE_ALERT
            putExtra(EXTRA_ITEMS_JSON, MeetingReminderPolicy.encodeItems(next.items))
            putExtra(EXTRA_FIRE_AT, next.fireAtMillis)
            when (next) {
                is NextAlert.Scheduled -> {
                    putExtra(EXTRA_AUTO_COUNT, 0)
                    putExtra(EXTRA_IS_TEST, false)
                    putExtra(EXTRA_FROM_SNOOZE, false)
                }
                is NextAlert.Snoozed -> {
                    putExtra(EXTRA_AUTO_COUNT, next.batch.autoCount)
                    putExtra(EXTRA_IS_TEST, next.batch.isTest)
                    putExtra(EXTRA_FROM_SNOOZE, true)
                }
            }
        }
        scheduleExactBroadcast(context, am, ALARM_REQUEST, wakeAt, intent)
    }

    internal fun buildSetAlarmIntent(items: List<MeetingReminderItem>, target: LocalTime): Intent {
        val first = items.first()
        val label = if (items.size == 1) first.title.take(60)
        else "${first.title.take(40)} 等 ${items.size} 个会议"
        return Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, target.hour)
            putExtra(AlarmClock.EXTRA_MINUTES, target.minute)
            putExtra(AlarmClock.EXTRA_MESSAGE, label)
            putExtra(AlarmClock.EXTRA_RINGTONE, AlarmClock.VALUE_RINGTONE_SILENT)
            putExtra(AlarmClock.EXTRA_VIBRATE, true)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    private fun scheduleExactBroadcast(
        context: Context,
        am: AlarmManager,
        requestCode: Int,
        triggerAtMillis: Long,
        intent: Intent,
    ) {
        val pi = PendingIntent.getBroadcast(
            context, requestCode, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        if (canScheduleExactAlarms(context)) {
            val showIntent = PendingIntent.getActivity(
                context, requestCode + 1, Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            am.setAlarmClock(AlarmManager.AlarmClockInfo(triggerAtMillis, showIntent), pi)
        } else {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pi)
        }
    }

    fun showMeetingInfoCard(
        context: Context,
        items: List<MeetingReminderItem>,
        alarmTime: LocalTime,
    ) {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val nm = ensureChannels(context) ?: return
        if (!nm.areNotificationsEnabled()) return
        val first = items.first()
        val startTime = formatLocalTime(first.startMillis)
        val alarmText = alarmTime.format(clockFormat)
        val title = if (items.size == 1) "$startTime ${first.title}"
        else "$startTime ${first.title} 等 ${items.size} 个会议"
        val summary = buildString {
            append("已设 $alarmText 系统静音闹钟")
            if (first.location.isNotBlank()) append(" · ${first.location}")
        }
        val openCalendarPi = PendingIntent.getActivity(
            context, ALERT_NOTIFICATION_ID,
            Intent(Intent.ACTION_VIEW, CalendarContract.CONTENT_URI.buildUpon()
                .appendPath("time").appendPath(first.startMillis.toString()).build()),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = Notification.Builder(context, CHANNEL_WAITING)
            .setSmallIcon(android.R.drawable.ic_menu_my_calendar)
            .setContentTitle(title)
            .setContentText(summary)
            .setStyle(Notification.BigTextStyle().bigText(summary))
            .setCategory(Notification.CATEGORY_EVENT)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setShowWhen(true)
            .setContentIntent(openCalendarPi)

        val joinUrl = items.firstNotNullOfOrNull { it.joinUrl.takeIf(String::isNotBlank) }
        if (joinUrl != null) {
            val joinPi = PendingIntent.getActivity(
                context, ALERT_NOTIFICATION_ID + 1,
                Intent(Intent.ACTION_VIEW, Uri.parse(joinUrl)),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(Notification.Action.Builder(null, "Join Link", joinPi).build())
        }
        nm.notify(ALERT_NOTIFICATION_ID, builder.build())
    }

    fun triggerTest(context: Context): String {
        ensureChannels(context)
        val now = System.currentTimeMillis()
        val fireAt = now + 60_000L
        val target = MeetingReminderPolicy.clockTargetMinute(fireAt, now, ZoneId.systemDefault())
        val item = MeetingReminderItem(
            key = "test:$now",
            title = "Outlook 会议静音闹钟测试",
            location = "免打扰/响铃均仅震动",
            startMillis = now + 15 * 60_000L,
            reminderMinutes = 15,
            fireAtMillis = fireAt,
            joinUrl = "https://teams.microsoft.com",
        )
        val am = context.getSystemService(AlarmManager::class.java)
        if (am != null) {
            val intent = Intent(context, MeetingReminderReceiver::class.java).apply {
                action = ACTION_FIRE_ALERT
                putExtra(EXTRA_ITEMS_JSON, MeetingReminderPolicy.encodeItems(listOf(item)))
                putExtra(EXTRA_FIRE_AT, fireAt)
                putExtra(EXTRA_AUTO_COUNT, 0)
                putExtra(EXTRA_IS_TEST, true)
                putExtra(EXTRA_FROM_SNOOZE, false)
            }
            scheduleExactBroadcast(context, am, ALARM_REQUEST + 10, now + 3_000L, intent)
            return "3 秒后将由后台写入 ${target.format(clockFormat)} 系统静音闹钟（可先切桌面测试）"
        }
        return "无法访问系统闹钟服务"
    }

    fun showWaitingNotification(context: Context, batch: SnoozeBatch) {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val nm = ensureChannels(context) ?: return
        if (!nm.areNotificationsEnabled()) return
        val first = batch.items.firstOrNull() ?: return
        val nextTime = formatLocalTime(batch.fireAtMillis)
        val title = if (batch.items.size == 1) first.title else "${first.title} 等 ${batch.items.size} 个会议"
        val text = "将于 $nextTime 再次持续震动提醒（点“知道了”取消）"
        val dismissPi = PendingIntent.getBroadcast(
            context, WAITING_NOTIFICATION_ID,
            Intent(context, MeetingReminderReceiver::class.java).apply {
                action = ACTION_DISMISS_WAITING
                putExtra(EXTRA_ITEMS_JSON, MeetingReminderPolicy.encodeItems(batch.items))
                putExtra(EXTRA_IS_TEST, batch.isTest)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val openCalendarPi = PendingIntent.getActivity(
            context, WAITING_NOTIFICATION_ID + 1,
            Intent(Intent.ACTION_VIEW, CalendarContract.CONTENT_URI.buildUpon()
                .appendPath("time").appendPath(first.startMillis.toString()).build()),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = Notification.Builder(context, CHANNEL_WAITING)
            .setSmallIcon(android.R.drawable.ic_menu_my_calendar)
            .setContentTitle(title)
            .setContentText(text)
            .setCategory(Notification.CATEGORY_REMINDER)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setShowWhen(true)
            .setContentIntent(openCalendarPi)
            .addAction(Notification.Action.Builder(null, "知道了", dismissPi).build())
            .build()
        nm.notify(WAITING_NOTIFICATION_ID, notification)
    }

    fun cancelWaitingNotification(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.cancel(WAITING_NOTIFICATION_ID)
    }

    fun formatLocalTime(millis: Long): String =
        Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).toLocalTime().format(clockFormat)
}

class MeetingReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val store = SecureStore(context)
        when (intent.action) {
            MeetingReminderScheduler.ACTION_FIRE_ALERT -> {
                val isTest = intent.getBooleanExtra(MeetingReminderScheduler.EXTRA_IS_TEST, false)
                if (!isTest && store.reminderMode != ReminderMode.SYSTEM_SILENT_ALARM) return
                val fromSnooze = intent.getBooleanExtra(MeetingReminderScheduler.EXTRA_FROM_SNOOZE, false)
                if (fromSnooze) {
                    store.pendingSnoozeJson = ""
                }
                val rawItems = intent.getStringExtra(MeetingReminderScheduler.EXTRA_ITEMS_JSON).orEmpty()
                val items = MeetingReminderPolicy.decodeItems(rawItems)
                if (items.isEmpty()) {
                    MeetingReminderScheduler.scheduleNext(context, store)
                    return
                }
                val fireAt = intent.getLongExtra(MeetingReminderScheduler.EXTRA_FIRE_AT, System.currentTimeMillis())
                val serviceIntent = Intent(context, MeetingAlertService::class.java).apply {
                    action = if (!fromSnooze && MeetingReminderScheduler.canTriggerBackgroundAlarm(context)) {
                        MeetingAlertService.ACTION_DISPATCH_CLOCK
                    } else {
                        MeetingAlertService.ACTION_START
                    }
                    putExtra(MeetingReminderScheduler.EXTRA_ITEMS_JSON, rawItems)
                    putExtra(MeetingReminderScheduler.EXTRA_FIRE_AT, fireAt)
                    putExtra(
                        MeetingReminderScheduler.EXTRA_AUTO_COUNT,
                        intent.getIntExtra(MeetingReminderScheduler.EXTRA_AUTO_COUNT, 0),
                    )
                    putExtra(MeetingReminderScheduler.EXTRA_IS_TEST, isTest)
                }
                runCatching { context.startForegroundService(serviceIntent) }
                    .onFailure { MeetingReminderScheduler.scheduleNext(context, store) }
            }
            MeetingReminderScheduler.ACTION_DISMISS_WAITING -> {
                val isTest = intent.getBooleanExtra(MeetingReminderScheduler.EXTRA_IS_TEST, false)
                val items = MeetingReminderPolicy.decodeItems(
                    intent.getStringExtra(MeetingReminderScheduler.EXTRA_ITEMS_JSON).orEmpty(),
                )
                store.pendingSnoozeJson = ""
                if (!isTest && items.isNotEmpty()) {
                    store.dismissedReminderKeys = store.dismissedReminderKeys + items.map { it.key }
                }
                MeetingReminderScheduler.cancelWaitingNotification(context)
                MeetingReminderScheduler.scheduleNext(context, store)
            }
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED -> {
                MeetingReminderScheduler.scheduleNext(context, store)
            }
        }
    }
}

class MeetingAlertService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var overlayAnchor: View? = null
    private var activeItems: List<MeetingReminderItem> = emptyList()
    private var activeAutoCount: Int = 0
    private var activeIsTest: Boolean = false
    private var handledByUser: Boolean = false
    private var pulseCount: Int = 0
    private var activeTag: String? = null

    private val autoSnoozeTimeout: Runnable = Runnable { finishByAutoSnooze() }
    private val watchPulseRunnable: Runnable = Runnable {
        if (handledByUser || activeItems.isEmpty()) return@Runnable
        val nm = getSystemService(NotificationManager::class.java) ?: return@Runnable
        cancelAlertNotification(nm)
        handler.postDelayed(repostAlertRunnable, WATCH_REPOST_GAP_MS)
    }
    private val repostAlertRunnable: Runnable = Runnable {
        if (handledByUser || activeItems.isEmpty()) return@Runnable
        pulseCount++
        postAlertNotification()
        handler.postDelayed(watchPulseRunnable, WATCH_PULSE_INTERVAL_MS)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISMISS -> {
                dismissActive(openCalendar = false, joinUrl = null)
                return START_NOT_STICKY
            }
            ACTION_OPEN_AND_DISMISS -> {
                dismissActive(openCalendar = true, joinUrl = null)
                return START_NOT_STICKY
            }
            ACTION_JOIN_AND_DISMISS -> {
                dismissActive(openCalendar = false, joinUrl = intent.getStringExtra(EXTRA_JOIN_URL))
                return START_NOT_STICKY
            }
            ACTION_SNOOZE -> {
                snoozeActive()
                return START_NOT_STICKY
            }
            ACTION_DISPATCH_CLOCK -> dispatchClockWithOverlayAnchor(intent)
            ACTION_START -> startAlert(intent)
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        finishByAutoSnooze()
    }

    override fun onDestroy() {
        cancelScheduledRunnables()
        removeOverlayAnchor()
        stopVibrating()
        releaseWakeLock()
        super.onDestroy()
    }

    private fun removeOverlayAnchor() {
        val view = overlayAnchor ?: return
        overlayAnchor = null
        runCatching { getSystemService(WindowManager::class.java)?.removeViewImmediate(view) }
    }

    private fun dispatchClockWithOverlayAnchor(intent: Intent) {
        val items = MeetingReminderPolicy.decodeItems(
            intent.getStringExtra(MeetingReminderScheduler.EXTRA_ITEMS_JSON).orEmpty(),
        )
        if (items.isEmpty()) {
            stopSelf()
            return
        }
        val isTest = intent.getBooleanExtra(MeetingReminderScheduler.EXTRA_IS_TEST, false)
        val fireAt = intent.getLongExtra(MeetingReminderScheduler.EXTRA_FIRE_AT, System.currentTimeMillis())

        val fgsNotification = buildFgsHolderNotification()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                MeetingReminderScheduler.FGS_NOTIFICATION_ID,
                fgsNotification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE,
            )
        } else {
            startForeground(MeetingReminderScheduler.FGS_NOTIFICATION_ID, fgsNotification)
        }

        if (!Settings.canDrawOverlays(this)) {
            startAlert(intent)
            return
        }

        val wm = getSystemService(WindowManager::class.java)
        val anchor = View(this)
        val lp = WindowManager.LayoutParams(
            1, 1,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }
        val attached = runCatching {
            wm?.addView(anchor, lp)
            overlayAnchor = anchor
        }.isSuccess

        if (!attached) {
            startAlert(intent)
            return
        }

        handler.postDelayed({
            val target = MeetingReminderPolicy.clockTargetMinute(
                fireAt, System.currentTimeMillis(), ZoneId.systemDefault(),
            )
            val setAlarmIntent = MeetingReminderScheduler.buildSetAlarmIntent(items, target)
            val started = runCatching { startActivity(setAlarmIntent) }.isSuccess
            handler.postDelayed({
                removeOverlayAnchor()
                if (started) {
                    val store = SecureStore(this)
                    MeetingReminderScheduler.showMeetingInfoCard(this, items, target)
                    if (!isTest) {
                        store.dismissedReminderKeys = store.dismissedReminderKeys + items.map { it.key }
                    }
                    MeetingReminderScheduler.scheduleNext(this, store)
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                } else {
                    startAlert(intent)
                }
            }, 500L)
        }, 150L)
    }

    private fun cancelScheduledRunnables() {
        handler.removeCallbacks(autoSnoozeTimeout)
        handler.removeCallbacks(watchPulseRunnable)
        handler.removeCallbacks(repostAlertRunnable)
    }

    private fun cancelAlertNotification(nm: NotificationManager? = getSystemService(NotificationManager::class.java)) {
        if (nm == null) return
        activeTag?.let { nm.cancel(it, MeetingReminderScheduler.ALERT_NOTIFICATION_ID) }
        nm.cancel(MeetingReminderScheduler.ALERT_NOTIFICATION_ID)
        activeTag = null
    }

    private fun postAlertNotification() {
        val nm = MeetingReminderScheduler.ensureChannels(this) ?: return
        val tag = "pulse_$pulseCount"
        activeTag = tag
        nm.notify(
            tag,
            MeetingReminderScheduler.ALERT_NOTIFICATION_ID,
            buildAlertNotification(activeItems, activeAutoCount, activeIsTest, pulseCount),
        )
    }

    private fun startAlert(intent: Intent) {
        val items = MeetingReminderPolicy.decodeItems(
            intent.getStringExtra(MeetingReminderScheduler.EXTRA_ITEMS_JSON).orEmpty(),
        )
        if (items.isEmpty()) {
            stopSelf()
            return
        }
        cancelScheduledRunnables()
        cancelAlertNotification()
        activeItems = items
        activeAutoCount = intent.getIntExtra(MeetingReminderScheduler.EXTRA_AUTO_COUNT, 0)
        activeIsTest = intent.getBooleanExtra(MeetingReminderScheduler.EXTRA_IS_TEST, false)
        handledByUser = false
        pulseCount = 1

        MeetingReminderScheduler.cancelWaitingNotification(this)
        val fgsNotification = buildFgsHolderNotification()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                MeetingReminderScheduler.FGS_NOTIFICATION_ID,
                fgsNotification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE,
            )
        } else {
            startForeground(MeetingReminderScheduler.FGS_NOTIFICATION_ID, fgsNotification)
        }
        // 真正的会议提醒作为普通非 ongoing 通知发出，并每 10 秒刷新一次触发手表持续震动。
        postAlertNotification()

        acquireWakeLock()
        startContinuousVibration()
        handler.postDelayed(watchPulseRunnable, WATCH_PULSE_INTERVAL_MS)
        handler.postDelayed(autoSnoozeTimeout, MeetingReminderPolicy.VIBRATE_DURATION_MS)
    }

    private fun dismissActive(openCalendar: Boolean, joinUrl: String?) {
        handledByUser = true
        cancelScheduledRunnables()
        stopVibrating()
        val store = SecureStore(this)
        store.pendingSnoozeJson = ""
        if (!activeIsTest && activeItems.isNotEmpty()) {
            store.dismissedReminderKeys = store.dismissedReminderKeys + activeItems.map { it.key }
        }
        cancelAlertNotification()
        MeetingReminderScheduler.cancelWaitingNotification(this)
        if (!joinUrl.isNullOrBlank()) {
            runCatching {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(joinUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        } else if (openCalendar) {
            val startMillis = activeItems.firstOrNull()?.startMillis ?: System.currentTimeMillis()
            runCatching {
                startActivity(
                    Intent(Intent.ACTION_VIEW, CalendarContract.CONTENT_URI.buildUpon()
                        .appendPath("time").appendPath(startMillis.toString()).build())
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        }
        MeetingReminderScheduler.scheduleNext(this, store)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun snoozeActive() {
        handledByUser = true
        cancelScheduledRunnables()
        stopVibrating()
        cancelAlertNotification()
        val store = SecureStore(this)
        if (activeItems.isNotEmpty()) {
            val batch = MeetingReminderPolicy.manualSnooze(activeItems, activeIsTest, System.currentTimeMillis())
            store.pendingSnoozeJson = MeetingReminderPolicy.encodeSnooze(batch)
            MeetingReminderScheduler.showWaitingNotification(this, batch)
        }
        MeetingReminderScheduler.scheduleNext(this, store)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun finishByAutoSnooze() {
        if (handledByUser) return
        cancelScheduledRunnables()
        stopVibrating()
        cancelAlertNotification()
        val store = SecureStore(this)
        val now = System.currentTimeMillis()
        val nextBatch = MeetingReminderPolicy.nextAutoSnooze(activeItems, activeAutoCount, activeIsTest, now)
        if (nextBatch != null) {
            store.pendingSnoozeJson = MeetingReminderPolicy.encodeSnooze(nextBatch)
            MeetingReminderScheduler.showWaitingNotification(this, nextBatch)
        } else {
            store.pendingSnoozeJson = ""
            if (!activeIsTest && activeItems.isNotEmpty()) {
                store.dismissedReminderKeys = store.dismissedReminderKeys + activeItems.map { it.key }
            }
            MeetingReminderScheduler.cancelWaitingNotification(this)
        }
        MeetingReminderScheduler.scheduleNext(this, store)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun buildFgsHolderNotification(): Notification {
        MeetingReminderScheduler.ensureChannels(this)
        return Notification.Builder(this, MeetingReminderScheduler.CHANNEL_FGS_HOLD)
            .setSmallIcon(android.R.drawable.ic_menu_my_calendar)
            .setContentTitle("会议震动提醒中")
            .setOngoing(true)
            .build()
    }

    private fun buildAlertNotification(
        items: List<MeetingReminderItem>,
        autoCount: Int,
        isTest: Boolean,
        pulse: Int,
    ): Notification {
        MeetingReminderScheduler.ensureChannels(this)
        val first = items.first()
        val startTime = MeetingReminderScheduler.formatLocalTime(first.startMillis)
        val prefix = if (isTest) "[测试] " else if (autoCount > 0) "[再次提醒] " else ""
        val title = if (items.size == 1) "$prefix$startTime ${first.title}"
        else "$prefix$startTime ${first.title} 等 ${items.size} 个会议"
        val pulseHint = if (pulse > 1) "（持续提醒 #$pulse）" else ""
        val summary = buildString {
            if (first.location.isNotBlank()) append("${first.location} · ")
            append("持续震动 60 秒，未关闭将于 5 分钟后再提醒$pulseHint")
        }

        val dismissPi = serviceActionPendingIntent(ACTION_DISMISS, 2001)
        val snoozePi = serviceActionPendingIntent(ACTION_SNOOZE, 2002)
        val openPi = serviceActionPendingIntent(ACTION_OPEN_AND_DISMISS, 2003)
        val deletePi = serviceActionPendingIntent(ACTION_DISMISS, 2004)
        val joinUrl = items.firstNotNullOfOrNull { it.joinUrl.takeIf(String::isNotBlank) }

        val builder = Notification.Builder(this, MeetingReminderScheduler.CHANNEL_ALERT)
            .setSmallIcon(android.R.drawable.ic_menu_my_calendar)
            .setContentTitle(title)
            .setContentText(summary)
            .setCategory(Notification.CATEGORY_EVENT)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setOnlyAlertOnce(false)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .setContentIntent(openPi)
            .setDeleteIntent(deletePi)
            .addAction(Notification.Action.Builder(null, "知道了", dismissPi).build())
            .addAction(Notification.Action.Builder(null, "5 分钟后再提醒", snoozePi).build())

        if (joinUrl != null) {
            val joinPi = PendingIntent.getService(
                this, 2005,
                Intent(this, MeetingAlertService::class.java)
                    .setAction(ACTION_JOIN_AND_DISMISS)
                    .putExtra(EXTRA_JOIN_URL, joinUrl),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(Notification.Action.Builder(null, "Join Link", joinPi).build())
        }

        if (items.size > 1) {
            val inbox = Notification.InboxStyle()
            items.take(6).forEach { item ->
                val t = MeetingReminderScheduler.formatLocalTime(item.startMillis)
                val loc = if (item.location.isNotBlank()) " · ${item.location}" else ""
                inbox.addLine("$t ${item.title}$loc")
            }
            inbox.setSummaryText("持续震动 60 秒，未关闭将于 5 分钟后再提醒")
            builder.setStyle(inbox)
        } else {
            builder.setStyle(Notification.BigTextStyle().bigText(summary))
        }
        return builder.build()
    }

    private fun serviceActionPendingIntent(action: String, requestCode: Int): PendingIntent =
        PendingIntent.getService(
            this, requestCode,
            Intent(this, MeetingAlertService::class.java).setAction(action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun startContinuousVibration() {
        val effect = VibrationEffect.createWaveform(VIBRATE_PATTERN, 0)
        if (Build.VERSION.SDK_INT >= 33) {
            val vibrator = getSystemService(VibratorManager::class.java)?.defaultVibrator ?: return
            val attrs = VibrationAttributes.Builder()
                .setUsage(VibrationAttributes.USAGE_ALARM)
                .build()
            vibrator.vibrate(effect, attrs)
        } else {
            @Suppress("DEPRECATION")
            val vibrator = getSystemService(Vibrator::class.java) ?: return
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .build()
            @Suppress("DEPRECATION")
            vibrator.vibrate(effect, attrs)
        }
    }

    private fun stopVibrating() {
        if (Build.VERSION.SDK_INT >= 33) {
            getSystemService(VibratorManager::class.java)?.defaultVibrator?.cancel()
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Vibrator::class.java)?.cancel()
        }
    }

    private fun acquireWakeLock() {
        releaseWakeLock()
        val pm = getSystemService(PowerManager::class.java) ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:meeting_vibrate").apply {
            setReferenceCounted(false)
            acquire(MeetingReminderPolicy.VIBRATE_DURATION_MS + 10_000L)
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    companion object {
        const val ACTION_START = "com.maxyuan.outlookcalsync.MEETING_ALERT_START"
        const val ACTION_DISPATCH_CLOCK = "com.maxyuan.outlookcalsync.MEETING_ALERT_DISPATCH_CLOCK"
        const val ACTION_DISMISS = "com.maxyuan.outlookcalsync.MEETING_ALERT_DISMISS"
        const val ACTION_SNOOZE = "com.maxyuan.outlookcalsync.MEETING_ALERT_SNOOZE"
        const val ACTION_OPEN_AND_DISMISS = "com.maxyuan.outlookcalsync.MEETING_ALERT_OPEN"
        const val ACTION_JOIN_AND_DISMISS = "com.maxyuan.outlookcalsync.MEETING_ALERT_JOIN"
        const val EXTRA_JOIN_URL = "join_url"
        private const val WATCH_PULSE_INTERVAL_MS = 10_000L
        private const val WATCH_REPOST_GAP_MS = 300L
        private val VIBRATE_PATTERN = longArrayOf(0L, 650L, 350L, 650L, 900L)
    }
}
