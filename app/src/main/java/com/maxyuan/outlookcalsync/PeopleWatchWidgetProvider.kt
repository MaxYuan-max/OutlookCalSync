package com.maxyuan.outlookcalsync

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.View
import android.widget.RemoteViews
import android.widget.RemoteViewsService
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

class PeopleWatchWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        for (id in appWidgetIds) {
            updateWidget(context, appWidgetManager, id)
        }
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        val prefs = widgetPrefs(context).edit()
        for (id in appWidgetIds) prefs.remove(dayOffsetKey(id))
        prefs.apply()
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        when (intent.action) {
            ACTION_TOGGLE_DAY -> {
                val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
                if (id != AppWidgetManager.INVALID_APPWIDGET_ID) {
                    val prefs = widgetPrefs(context)
                    val cur = prefs.getInt(dayOffsetKey(id), 0)
                    prefs.edit().putInt(dayOffsetKey(id), if (cur == 0) 1 else 0).apply()
                    val mgr = AppWidgetManager.getInstance(context)
                    updateWidget(context, mgr, id)
                    mgr.notifyAppWidgetViewDataChanged(id, R.id.widget_list)
                }
            }
            ACTION_REFRESH -> {
                SyncWorker.syncNow(context)
                refreshAll(context)
            }
        }
    }

    companion object {
        const val ACTION_TOGGLE_DAY = "com.maxyuan.outlookcalsync.PW_WIDGET_TOGGLE_DAY"
        const val ACTION_REFRESH = "com.maxyuan.outlookcalsync.PW_WIDGET_REFRESH"

        private val dayFormat = DateTimeFormatter.ofPattern("M/d", Locale.ROOT)

        internal fun widgetPrefs(context: Context) =
            context.getSharedPreferences("pw_widget", Context.MODE_PRIVATE)

        internal fun dayOffsetKey(appWidgetId: Int) = "day_offset_$appWidgetId"

        fun refreshAll(context: Context) {
            val mgr = AppWidgetManager.getInstance(context) ?: return
            val ids = mgr.getAppWidgetIds(ComponentName(context, PeopleWatchWidgetProvider::class.java))
            if (ids.isEmpty()) return
            for (id in ids) {
                updateWidget(context, mgr, id)
            }
            mgr.notifyAppWidgetViewDataChanged(ids, R.id.widget_list)
        }

        internal fun updateWidget(context: Context, manager: AppWidgetManager, appWidgetId: Int) {
            val offset = widgetPrefs(context).getInt(dayOffsetKey(appWidgetId), 0).coerceIn(0, 1)
            val zone = ZoneId.systemDefault()
            val date = LocalDate.now(zone).plusDays(offset.toLong())
            val store = SecureStore(context)
            val snapshot = SecondaryCalendarStore.load(context)
            val events = PeopleWatchTimeline.eventsOnDate(
                events = snapshot.events,
                date = date,
                zone = zone,
                hideUnknown = store.peopleWatchHideUnknown,
            )

            val views = RemoteViews(context.packageName, R.layout.widget_people_watch)
            val title = snapshot.calendarNames.takeIf { it.isNotEmpty() }?.joinToString(" · ") ?: "People Watch"
            val dayLabel = if (offset == 0) "今天" else "明天"
            views.setTextViewText(R.id.widget_title, title)
            views.setTextViewText(R.id.widget_subtitle, "$dayLabel ${date.format(dayFormat)} · ${events.size} 条")
            views.setTextViewText(R.id.widget_toggle_day, if (offset == 0) "看明天" else "看今天")

            val openIntent = Intent(context, PeopleWatchActivity::class.java).apply {
                putExtra(PeopleWatchActivity.EXTRA_DATE, date.toString())
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            val openPi = PendingIntent.getActivity(
                context,
                3000 + appWidgetId,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            views.setOnClickPendingIntent(R.id.widget_header_tap, openPi)

            val togglePi = PendingIntent.getBroadcast(
                context,
                3100 + appWidgetId,
                Intent(context, PeopleWatchWidgetProvider::class.java)
                    .setAction(ACTION_TOGGLE_DAY)
                    .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            views.setOnClickPendingIntent(R.id.widget_toggle_day, togglePi)

            val refreshPi = PendingIntent.getBroadcast(
                context,
                3200 + appWidgetId,
                Intent(context, PeopleWatchWidgetProvider::class.java)
                    .setAction(ACTION_REFRESH),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            views.setOnClickPendingIntent(R.id.widget_refresh, refreshPi)

            val serviceIntent = Intent(context, PeopleWatchWidgetService::class.java).apply {
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
                // data 含 appWidgetId 避免 Android 复用不同实例的 RemoteViewsFactory
                data = Uri.parse("outlookcalsync://pw_widget/$appWidgetId")
            }
            @Suppress("DEPRECATION")
            views.setRemoteAdapter(R.id.widget_list, serviceIntent)
            views.setEmptyView(R.id.widget_list, R.id.widget_empty)

            val itemTemplatePi = PendingIntent.getActivity(
                context,
                3300 + appWidgetId,
                Intent(context, PeopleWatchActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
            views.setPendingIntentTemplate(R.id.widget_list, itemTemplatePi)

            manager.updateAppWidget(appWidgetId, views)
        }
    }
}

class PeopleWatchWidgetService : RemoteViewsService() {
    override fun onGetViewFactory(intent: Intent): RemoteViewsFactory {
        val widgetId = intent.getIntExtra(
            AppWidgetManager.EXTRA_APPWIDGET_ID,
            AppWidgetManager.INVALID_APPWIDGET_ID,
        )
        return PeopleWatchRemoteViewsFactory(applicationContext, widgetId)
    }
}

private class PeopleWatchRemoteViewsFactory(
    private val context: Context,
    private val appWidgetId: Int,
) : RemoteViewsService.RemoteViewsFactory {
    private var items: List<SecondaryEvent> = emptyList()
    private var targetDate: LocalDate = LocalDate.now()
    private val accentColors = intArrayOf(
        0xFF38BDF8.toInt(),
        0xFF2DD4BF.toInt(),
        0xFFA78BFA.toInt(),
        0xFFFB923C.toInt(),
        0xFF4ADE80.toInt(),
        0xFFF472B6.toInt(),
        0xFFFACC15.toInt(),
        0xFF818CF8.toInt(),
    )

    override fun onCreate() {}

    override fun onDataSetChanged() {
        val offset = PeopleWatchWidgetProvider.widgetPrefs(context)
            .getInt(PeopleWatchWidgetProvider.dayOffsetKey(appWidgetId), 0)
            .coerceIn(0, 1)
        val zone = ZoneId.systemDefault()
        targetDate = LocalDate.now(zone).plusDays(offset.toLong())
        val hideUnknown = SecureStore(context).peopleWatchHideUnknown
        val snap = SecondaryCalendarStore.load(context)
        items = PeopleWatchTimeline.eventsOnDate(snap.events, targetDate, zone, hideUnknown = hideUnknown)
            .sortedWith(compareBy<SecondaryEvent> { !it.isAllDay }.thenBy { it.startMillis }.thenBy { it.subject })
    }

    override fun onDestroy() {
        items = emptyList()
    }

    override fun getCount(): Int = items.size

    override fun getViewAt(position: Int): RemoteViews {
        val rv = RemoteViews(context.packageName, R.layout.widget_people_watch_item)
        val event = items.getOrNull(position) ?: return rv
        val zone = ZoneId.systemDefault()
        val people = PeopleWatchTimeline.extractPeople(event)
        val seed = people.organizer.ifBlank { people.attendees.firstOrNull() ?: event.subject }
        val accent = accentColors[PeopleWatchTimeline.colorIndexFor(seed, accentColors.size)]

        val timeText = PeopleWatchTimeline.formatTimeRange(event, zone)
        val who = PeopleWatchTimeline.briefPeopleLabel(people)
        val meta = buildList {
            add(timeText)
            if (who.isNotEmpty()) add(who)
            if (event.location.isNotBlank()) add(event.location)
        }.joinToString(" · ")

        rv.setInt(R.id.widget_item_bar, "setColorFilter", accent)
        rv.setTextViewText(R.id.widget_item_title, event.subject)
        rv.setTextViewText(R.id.widget_item_meta, meta)
        rv.setViewVisibility(R.id.widget_item_meta, if (meta.isEmpty()) View.GONE else View.VISIBLE)

        val fillIn = Intent().apply {
            putExtra(PeopleWatchActivity.EXTRA_DATE, targetDate.toString())
            putExtra(PeopleWatchActivity.EXTRA_EVENT_KEY, event.key)
        }
        rv.setOnClickFillInIntent(R.id.widget_item_root, fillIn)
        return rv
    }

    override fun getLoadingView(): RemoteViews? = null
    override fun getViewTypeCount(): Int = 1
    override fun getItemId(position: Int): Long = items.getOrNull(position)?.key?.hashCode()?.toLong() ?: position.toLong()
    override fun hasStableIds(): Boolean = true
}
