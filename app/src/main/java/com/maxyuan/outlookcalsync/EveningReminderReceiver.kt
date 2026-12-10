package com.maxyuan.outlookcalsync

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.CalendarContract
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.concurrent.thread

internal object EveningReminder {
    const val ACTION = "com.maxyuan.outlookcalsync.EVENING_REMINDER"
    const val EXTRA_DATE = "evening_reminder_date"
    private const val LEGACY_CHANNEL = "outlook_evening_reminder"
    private const val CHANNEL = "outlook_evening_reminder_high"
    private const val NOTIFICATION_ID = 1002
    private const val ALARM_REQUEST = 1240
    private const val MAX_LINES = 6

    private fun ensureChannel(context: Context): NotificationManager? {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return null
        manager.deleteNotificationChannel(LEGACY_CHANNEL)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "次日上午日程预告", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "前一天晚些时候在通知栏和横幅提醒次日中午前已同步的 Outlook 日程"
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                enableVibration(true)
                setShowBadge(true)
            },
        )
        return manager
    }

    fun schedule(
        context: Context,
        store: SecureStore = SecureStore(context),
        skipToday: Boolean = false,
    ) {
        val manager = context.getSystemService(AlarmManager::class.java) ?: return
        val intent = Intent(context, EveningReminderReceiver::class.java).setAction(ACTION)
        if (!store.eveningReminderEnabled) {
            PendingIntent.getBroadcast(context, ALARM_REQUEST, intent, PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)
                ?.let { manager.cancel(it); it.cancel() }
            context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
            return
        }
        ensureChannel(context)

        val plan = EveningReminderPolicy.nextAlarm(
            Instant.now(), ZoneId.systemDefault(), EveningReminderPolicy.timeFor(store.eveningReminderMinute),
            store.eveningReminderHandledDate, skipToday = skipToday,
        )
        intent.putExtra(EXTRA_DATE, plan.date.toString())
        val pending = PendingIntent.getBroadcast(
            context, ALARM_REQUEST, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        if (MeetingReminderScheduler.canScheduleExactAlarms(context)) {
            manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, plan.at.toEpochMilli(), pending)
        } else {
            manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, plan.at.toEpochMilli(), pending)
        }
    }

    fun show(
        context: Context,
        window: MorningWindow,
        events: List<MorningEvent>,
        isTest: Boolean = false,
    ): Boolean {
        if ((!isTest && events.isEmpty()) || (Build.VERSION.SDK_INT >= 33 &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)) return false
        val manager = ensureChannel(context) ?: return false
        if (!manager.areNotificationsEnabled()) return false
        val openCalendar = PendingIntent.getActivity(
            context, NOTIFICATION_ID,
            Intent(Intent.ACTION_VIEW, CalendarContract.CONTENT_URI.buildUpon()
                .appendPath("time").appendPath(window.startMillis.toString()).build()),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val title: String
        val contentText: String
        val style: Notification.Style
        if (events.isEmpty()) {
            title = "明天中午前暂无日程（测试预览）"
            contentText = "通知栏与横幅提醒已就绪，有早间日程时会显示在此处"
            style = Notification.BigTextStyle().bigText(contentText)
        } else {
            val prefix = if (isTest) "[测试] " else ""
            title = "${prefix}明天中午前有 ${events.size} 项日程"
            val firstLine = window.previewLine(events.first())
            val extraCount = events.size - MAX_LINES
            contentText = if (events.size == 1) firstLine else "$firstLine 等 ${events.size} 项"
            style = Notification.InboxStyle().apply {
                events.take(MAX_LINES).forEach { addLine(window.previewLine(it)) }
                if (extraCount > 0) setSummaryText("还有 $extraCount 项，打开日历查看")
            }
        }

        val digest = Notification.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_my_calendar)
            .setContentTitle(title)
            .setContentText(contentText)
            .setStyle(style)
            .setCategory(Notification.CATEGORY_REMINDER)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setShowWhen(true)
            .setAutoCancel(true)
            .setContentIntent(openCalendar)
            .addAction(Notification.Action.Builder(null, "打开日历", openCalendar).build())
            .build()
        manager.notify(NOTIFICATION_ID, digest)
        return true
    }
}

/** 此提醒独立于自动同步：只读取本地日历，不访问 Graph，也不触发同步。 */
class EveningReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val store = SecureStore(context)
        if (intent.action != EveningReminder.ACTION) {
            if (intent.action in setOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_TIME_CHANGED,
                    Intent.ACTION_TIMEZONE_CHANGED, Intent.ACTION_MY_PACKAGE_REPLACED)) {
                EveningReminder.schedule(context, store)
            }
            return
        }

        val zone = ZoneId.systemDefault()
        val now = Instant.now()
        val date = intent.getStringExtra(EveningReminder.EXTRA_DATE)?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        val due = store.eveningReminderEnabled && EveningReminderPolicy.isDue(
            date, now, zone, EveningReminderPolicy.timeFor(store.eveningReminderMinute), store.eveningReminderHandledDate,
        )
        if (!due || date == null) {
            EveningReminder.schedule(context, store)
            return
        }
        val hasPermissions =
            context.checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED &&
                (Build.VERSION.SDK_INT < 33 ||
                    context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)
        if (!hasPermissions) {
            EveningReminder.schedule(context, store, skipToday = true)
            return
        }
        store.eveningReminderHandledDate = date
        EveningReminder.schedule(context, store)

        val pending = goAsync()
        val app = context.applicationContext
        thread(name = "outlook-morning-digest") {
            try {
                val window = MorningWindow(date.plusDays(1), zone)
                val events = runCatching { loadMorningDigest(app.contentResolver, window, store.selectedCalendarIds) }
                    .getOrNull().orEmpty()
                if (store.eveningReminderEnabled && LocalDate.now(ZoneId.systemDefault()) == date) {
                    EveningReminder.show(app, window, events)
                }
            } finally {
                pending.finish()
            }
        }
    }
}
