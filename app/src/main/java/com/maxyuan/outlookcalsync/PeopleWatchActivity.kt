package com.maxyuan.outlookcalsync

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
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
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.WeekFields
import java.util.Locale

class PeopleWatchActivity : Activity() {
    private lateinit var store: SecureStore
    private lateinit var palette: UiPalette
    private lateinit var monthTitleView: TextView
    private lateinit var weekNumView: TextView
    private lateinit var syncHintView: TextView
    private lateinit var filterToggleBtn: TextView
    private lateinit var modeToggleBtn: TextView
    private lateinit var weekGrid: LinearLayout
    private lateinit var filterPanel: LinearLayout
    private lateinit var searchInput: EditText
    private lateinit var clearSearchBtn: TextView
    private lateinit var hideUnknownChip: TextView
    private lateinit var peopleStripScroll: HorizontalScrollView
    private lateinit var peopleStrip: LinearLayout
    private lateinit var allDayContainer: LinearLayout
    private lateinit var agendaScroll: ScrollView
    private lateinit var agendaList: LinearLayout
    private lateinit var timelineScroll: ScrollView
    private lateinit var timelineView: HourlyTimelineView
    private lateinit var emptyOverlay: LinearLayout
    private lateinit var emptyText: TextView
    private lateinit var emptyActionBtn: TextView
    private lateinit var todayFab: TextView

    private val zone: ZoneId get() = ZoneId.systemDefault()
    private var snapshot: SecondarySnapshot = SecondarySnapshot.EMPTY
    private var selectedDate: LocalDate = LocalDate.now()
    private var selectedPerson: String? = null
    private var searchQuery: String = ""
    private var hideUnknown: Boolean = false
    private var timelineMode: Boolean = false
    private var filterExpanded: Boolean = false
    private var pendingScrollToInitial: Boolean = true
    private var pendingOpenEventKey: String? = null

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key in setOf("secondaryCacheUpdatedAt", "last")) {
            runOnUiThread { reloadSnapshot(autoScroll = false) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = SecureStore(this)
        hideUnknown = store.peopleWatchHideUnknown
        timelineMode = store.peopleWatchTimelineMode
        palette = UiPalette.from(this)
        applyIntentTarget(intent)
        buildUi()
        reloadSnapshot(autoScroll = true)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) {
            setIntent(intent)
            applyIntentTarget(intent)
            pendingScrollToInitial = true
            reloadSnapshot(autoScroll = true)
        }
    }

    override fun onResume() {
        super.onResume()
        store.listen(prefsListener)
        reloadSnapshot(autoScroll = false)
    }

    override fun onPause() {
        store.unlisten(prefsListener)
        super.onPause()
    }

    private fun applyIntentTarget(intent: Intent?) {
        val dateStr = intent?.getStringExtra(EXTRA_DATE)
        if (!dateStr.isNullOrBlank()) {
            runCatching { LocalDate.parse(dateStr) }.getOrNull()?.let { selectedDate = it }
        }
        pendingOpenEventKey = intent?.getStringExtra(EXTRA_EVENT_KEY)?.takeIf { it.isNotBlank() }
    }

    private fun buildUi() {
        val outerFrame = FrameLayout(this).apply {
            setBackgroundColor(palette.bg)
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        // Top header (2 clean rows so "2026年12月 第50周" never clips)
        val headerRow1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(14), dp(14), dp(4))
        }
        val titleLine = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        monthTitleView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(palette.textPrimary)
            maxLines = 1
        }
        weekNumView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(palette.textSecondary)
            setPadding(dp(10), dp(2), 0, 0)
            maxLines = 1
        }
        titleLine.addView(monthTitleView)
        titleLine.addView(weekNumView)

        val refreshBtn = pillButton("刷新", palette.chipBg, palette.textPrimary) {
            SyncWorker.syncNow(this)
            toast("正在同步最新日程…")
        }
        val settingsBtn = pillButton("⚙", palette.chipBg, palette.textSecondary) {
            startActivity(Intent(this, MainActivity::class.java))
        }
        headerRow1.addView(titleLine)
        headerRow1.addView(refreshBtn)
        headerRow1.addView(spacer(dp(6)))
        headerRow1.addView(settingsBtn)
        root.addView(headerRow1)

        val headerRow2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(2), dp(14), dp(6))
        }
        syncHintView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(palette.textMuted)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        filterToggleBtn = pillButton("筛选", palette.chipBg, palette.textPrimary) {
            filterExpanded = !filterExpanded
            renderAll()
        }
        modeToggleBtn = pillButton("时间轴", palette.chipBg, palette.textPrimary) {
            timelineMode = !timelineMode
            store.peopleWatchTimelineMode = timelineMode
            pendingScrollToInitial = true
            renderAll()
        }
        headerRow2.addView(syncHintView)
        headerRow2.addView(spacer(dp(8)))
        headerRow2.addView(filterToggleBtn)
        headerRow2.addView(spacer(dp(6)))
        headerRow2.addView(modeToggleBtn)
        root.addView(headerRow2)

        // Week navigation + 7-day Calendar strip (日 一 二 三 四 五 六), matching ColorOS Calendar
        val weekBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(8), dp(6), dp(10))
        }
        val prevWeekBtn = TextView(this).apply {
            text = "‹"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setTextColor(palette.textMuted)
            gravity = Gravity.CENTER
            setPadding(dp(6), dp(8), dp(6), dp(8))
            setOnClickListener {
                selectedDate = selectedDate.minusWeeks(1)
                pendingScrollToInitial = true
                renderAll()
            }
        }
        weekGrid = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val nextWeekBtn = TextView(this).apply {
            text = "›"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setTextColor(palette.textMuted)
            gravity = Gravity.CENTER
            setPadding(dp(6), dp(8), dp(6), dp(8))
            setOnClickListener {
                selectedDate = selectedDate.plusWeeks(1)
                pendingScrollToInitial = true
                renderAll()
            }
        }
        weekBar.addView(prevWeekBtn)
        weekBar.addView(weekGrid)
        weekBar.addView(nextWeekBtn)
        root.addView(weekBar)

        // Collapsible filter panel (kept hidden by default to stay as clean as system calendar)
        filterPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        val filterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(2), dp(16), dp(6))
        }
        val searchBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedRect(palette.cardBg, dp(12).toFloat(), palette.divider, dp(1))
            setPadding(dp(12), dp(4), dp(8), dp(4))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        searchInput = EditText(this).apply {
            hint = "搜人名 / 会议 / 地点…"
            setHintTextColor(palette.textMuted)
            setTextColor(palette.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            background = null
            setSingleLine(true)
            setPadding(0, dp(4), dp(4), dp(4))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    searchQuery = s?.toString().orEmpty()
                    clearSearchBtn.visibility = if (searchQuery.isEmpty()) View.GONE else View.VISIBLE
                    renderAll()
                }
            })
        }
        clearSearchBtn = TextView(this).apply {
            text = "✕"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(palette.textSecondary)
            setPadding(dp(6), dp(2), dp(4), dp(2))
            visibility = View.GONE
            setOnClickListener { searchInput.setText("") }
        }
        searchBox.addView(searchInput)
        searchBox.addView(clearSearchBtn)

        hideUnknownChip = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(10), dp(7), dp(10), dp(7))
            setOnClickListener {
                hideUnknown = !hideUnknown
                store.peopleWatchHideUnknown = hideUnknown
                PeopleWatchWidgetProvider.refreshAll(applicationContext)
                renderAll()
            }
        }
        filterRow.addView(searchBox)
        filterRow.addView(spacer(dp(8)))
        filterRow.addView(hideUnknownChip)
        filterPanel.addView(filterRow)

        peopleStrip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(16), dp(2), dp(16), dp(8))
        }
        peopleStripScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(peopleStrip)
        }
        filterPanel.addView(peopleStripScroll)
        root.addView(filterPanel)

        // All-day banner (used in timeline mode)
        allDayContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(2), dp(16), dp(6))
            visibility = View.GONE
        }
        root.addView(allDayContainer)

        // Content body: ColorOS-style agenda list (default) OR hourly timeline view
        val bodyFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        // 1) ColorOS Calendar-style vertical card list
        agendaList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(88))
        }
        agendaScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = true
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
            )
            addView(agendaList)
        }

        // 2) Optional hourly timeline view
        timelineView = HourlyTimelineView(this, palette) { event -> showEventDetail(event) }
        timelineScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = true
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
            )
            addView(
                timelineView,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }

        // Empty state overlay
        emptyOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(32), dp(32), dp(32), dp(64))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        emptyText = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(palette.textSecondary)
            gravity = Gravity.CENTER
        }
        emptyActionBtn = pillButton("立即同步", palette.todayBlue, Color.WHITE) {
            if (snapshot.events.isEmpty()) {
                SyncWorker.syncNow(this)
                toast("已触发同步，请稍候…")
            } else {
                selectedPerson = null
                searchInput.setText("")
                if (hideUnknown) {
                    hideUnknown = false
                    store.peopleWatchHideUnknown = false
                    PeopleWatchWidgetProvider.refreshAll(applicationContext)
                }
                renderAll()
            }
        }.apply {
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            lp.topMargin = dp(14)
            layoutParams = lp
        }
        emptyOverlay.addView(emptyText)
        emptyOverlay.addView(emptyActionBtn)

        bodyFrame.addView(agendaScroll)
        bodyFrame.addView(timelineScroll)
        bodyFrame.addView(emptyOverlay)
        root.addView(bodyFrame)

        // Floating "今" circular button in bottom-right (matching ColorOS Calendar)
        todayFab = TextView(this).apply {
            text = "今"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(palette.todayBlue)
            gravity = Gravity.CENTER
            elevation = dp(6).toFloat()
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(palette.fabBg)
                setStroke(dp(1), palette.divider)
            }
            val size = dp(52)
            layoutParams = FrameLayout.LayoutParams(size, size, Gravity.BOTTOM or Gravity.END).apply {
                marginEnd = dp(20)
                bottomMargin = dp(22)
            }
            setOnClickListener {
                selectedDate = LocalDate.now(zone)
                pendingScrollToInitial = true
                renderAll()
            }
        }

        outerFrame.addView(root)
        outerFrame.addView(todayFab)

        setContentView(outerFrame)
        ViewCompat.setOnApplyWindowInsetsListener(outerFrame) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
    }

    private fun reloadSnapshot(autoScroll: Boolean) {
        snapshot = SecondaryCalendarStore.load(applicationContext)
        if (autoScroll) pendingScrollToInitial = true
        renderAll()
        val keyToOpen = pendingOpenEventKey
        if (keyToOpen != null) {
            pendingOpenEventKey = null
            snapshot.events.firstOrNull { it.key == keyToOpen }?.let { showEventDetail(it) }
        }
    }

    private fun hasActiveFilter(): Boolean =
        searchQuery.isNotBlank() || selectedPerson != null || hideUnknown

    private fun renderAll() {
        updateHeader()
        updateFilterPanel()
        renderWeekStrip()

        val agenda = PeopleWatchTimeline.buildDayAgenda(
            events = snapshot.events,
            date = selectedDate,
            zone = zone,
            query = searchQuery,
            personFilter = selectedPerson,
            hideUnknown = hideUnknown,
            paletteSize = palette.eventPalettes.size,
        )
        val isToday = selectedDate == LocalDate.now(zone)
        todayFab.visibility = if (isToday && !timelineMode) View.GONE else View.VISIBLE

        if (timelineMode) {
            agendaScroll.visibility = View.GONE
            timelineScroll.visibility = View.VISIBLE
            renderAllDayBanner(agenda.allDay)
            timelineView.setAgenda(agenda.timed, isToday)
            if (pendingScrollToInitial) {
                pendingScrollToInitial = false
                scrollTimelineToBestHour(agenda.timed, isToday)
            }
        } else {
            timelineScroll.visibility = View.GONE
            allDayContainer.visibility = View.GONE
            agendaScroll.visibility = View.VISIBLE
            renderAgendaCards(agenda.allDay, agenda.timed)
            if (pendingScrollToInitial) {
                pendingScrollToInitial = false
                agendaScroll.post { agendaScroll.scrollTo(0, 0) }
            }
        }

        if (agenda.totalCount == 0) {
            emptyOverlay.visibility = View.VISIBLE
            if (snapshot.events.isEmpty()) {
                emptyText.text = "暂无缓存的 People Watch 日程\n点下方按钮立即同步一次即可查看"
                emptyActionBtn.text = "立即同步"
                emptyActionBtn.visibility = View.VISIBLE
            } else if (hasActiveFilter()) {
                emptyText.text = "${formatMonthDay(selectedDate)} 在当前筛选下暂无匹配日程"
                emptyActionBtn.text = "清除筛选"
                emptyActionBtn.visibility = View.VISIBLE
            } else {
                emptyText.text = "${formatMonthDay(selectedDate)} 暂无日程"
                emptyActionBtn.visibility = View.GONE
            }
        } else {
            emptyOverlay.visibility = View.GONE
        }
    }

    private fun updateHeader() {
        val weekOfYear = selectedDate.get(WeekFields.SUNDAY_START.weekOfWeekBasedYear())
        monthTitleView.text = "${selectedDate.year}年${selectedDate.monthValue}月"
        weekNumView.text = "第${weekOfYear}周"
        val sourceLabel = snapshot.calendarNames.takeIf { it.isNotEmpty() }?.joinToString(" · ") ?: "People Watch"
        val updated = if (snapshot.updatedAtMillis > 0L) {
            Instant.ofEpochMilli(snapshot.updatedAtMillis)
                .atZone(zone)
                .format(DateTimeFormatter.ofPattern("MM-dd HH:mm", Locale.ROOT))
        } else "尚未同步"
        syncHintView.text = "$sourceLabel · 更新 $updated"

        modeToggleBtn.text = if (timelineMode) "列表" else "时间轴"
        val filterActive = filterExpanded || hasActiveFilter()
        filterToggleBtn.text = if (hasActiveFilter()) "筛选•" else "筛选"
        filterToggleBtn.background = roundedRect(
            if (filterActive) palette.todayBlue else palette.chipBg,
            dp(14).toFloat(),
        )
        filterToggleBtn.setTextColor(if (filterActive) Color.WHITE else palette.textPrimary)
    }

    private fun updateFilterPanel() {
        val visible = filterExpanded || hasActiveFilter()
        filterPanel.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible) return

        hideUnknownChip.text = if (hideUnknown) "已隐藏未知" else "隐藏未知"
        hideUnknownChip.background = roundedRect(
            if (hideUnknown) palette.todayBlue else palette.chipBg,
            dp(12).toFloat(),
            if (hideUnknown) palette.todayBlue else palette.divider,
            dp(1),
        )
        hideUnknownChip.setTextColor(if (hideUnknown) Color.WHITE else palette.textSecondary)

        peopleStrip.removeAllViews()
        val dayRaw = PeopleWatchTimeline.eventsOnDate(snapshot.events, selectedDate, zone, hideUnknown = hideUnknown)
        val people = PeopleWatchTimeline.frequentPeople(if (dayRaw.isNotEmpty()) dayRaw else snapshot.events, limit = 12)
        if (people.isEmpty()) {
            peopleStripScroll.visibility = View.GONE
            return
        }
        peopleStripScroll.visibility = View.VISIBLE
        fun addChip(label: String, active: Boolean, onClick: () -> Unit) {
            val tv = TextView(this).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(dp(11), dp(5), dp(11), dp(5))
                background = roundedRect(
                    if (active) palette.todayBlue else palette.chipBg,
                    dp(14).toFloat(),
                )
                setTextColor(if (active) Color.WHITE else palette.textPrimary)
                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                )
                lp.marginEnd = dp(6)
                layoutParams = lp
                setOnClickListener { onClick() }
            }
            peopleStrip.addView(tv)
        }
        addChip("全部", selectedPerson == null) {
            selectedPerson = null
            renderAll()
        }
        for (person in people) {
            val active = selectedPerson.equals(person, ignoreCase = true)
            addChip(person, active) {
                selectedPerson = if (active) null else person
                renderAll()
            }
        }
    }

    private fun renderWeekStrip() {
        weekGrid.removeAllViews()
        val today = LocalDate.now(zone)
        // Sunday-first 7-day week matching ColorOS Calendar ("日 一 二 三 四 五 六")
        val daysSinceSunday = selectedDate.dayOfWeek.value % 7
        val weekStart = selectedDate.minusDays(daysSinceSunday.toLong())
        val labels = arrayOf("日", "一", "二", "三", "四", "五", "六")

        for (i in 0..6) {
            val date = weekStart.plusDays(i.toLong())
            val isSelected = date == selectedDate
            val isToday = date == today
            val hasEvents = PeopleWatchTimeline.eventsOnDate(
                snapshot.events, date, zone, searchQuery, selectedPerson, hideUnknown,
            ).isNotEmpty()

            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setPadding(dp(2), dp(2), dp(2), dp(4))
                setOnClickListener {
                    if (selectedDate != date) {
                        selectedDate = date
                        pendingScrollToInitial = true
                        renderAll()
                    }
                }
            }
            val dowTv = TextView(this).apply {
                text = labels[i]
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(palette.textSecondary)
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, dp(8))
            }
            val circleSize = dp(40)
            val dayTv = TextView(this).apply {
                text = date.dayOfMonth.toString()
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f)
                setTypeface(null, if (isSelected || isToday) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(
                    when {
                        isSelected -> palette.selectedDayText
                        isToday -> palette.todayBlue
                        else -> palette.textPrimary
                    },
                )
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(circleSize, circleSize)
                if (isSelected) {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(palette.selectedDayCircle)
                    }
                }
            }
            val dotSize = dp(5)
            val dot = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(dotSize, dotSize).apply {
                    topMargin = dp(5)
                }
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(if (hasEvents) palette.eventDot else Color.TRANSPARENT)
                }
            }
            col.addView(dowTv)
            col.addView(dayTv)
            col.addView(dot)
            weekGrid.addView(col)
        }
    }

    /** ColorOS 系统日历同款卡片列表：深色大圆角卡片 + 左侧彩色竖条 + 标题 + 时间/地点 + 参会人摘要。 */
    private fun renderAgendaCards(allDay: List<SecondaryEvent>, timed: List<TimelineBlock>) {
        agendaList.removeAllViews()
        for (event in allDay) {
            val people = PeopleWatchTimeline.extractPeople(event)
            val colorPair = palette.eventPalettes[
                PeopleWatchTimeline.colorIndexFor(
                    people.organizer.ifBlank { event.subject },
                    palette.eventPalettes.size,
                ),
            ]
            agendaList.addView(buildAgendaCard(event, people, "全天", colorPair.accent))
        }
        val sortedTimed = timed.sortedWith(
            compareBy<TimelineBlock> { it.event.startMillis }
                .thenBy { it.event.endMillis }
                .thenBy { it.event.subject },
        )
        for (block in sortedTimed) {
            val colorPair = palette.eventPalettes[block.colorIndex % palette.eventPalettes.size]
            val timeRange = PeopleWatchTimeline.formatTimeRange(block.event, zone)
            agendaList.addView(buildAgendaCard(block.event, block.people, timeRange, colorPair.accent))
        }
    }

    private fun buildAgendaCard(
        event: SecondaryEvent,
        people: EventPeople,
        timeText: String,
        accentColor: Int,
    ): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedRect(palette.cardBg, dp(16).toFloat())
            setPadding(dp(14), dp(15), dp(16), dp(15))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = dp(11)
            }
            setOnClickListener { showEventDetail(event) }
        }

        val bar = View(this).apply {
            background = roundedRect(accentColor, dp(2).toFloat())
            layoutParams = LinearLayout.LayoutParams(dp(4), ViewGroup.LayoutParams.MATCH_PARENT).apply {
                marginEnd = dp(13)
            }
        }

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val titleTv = TextView(this).apply {
            text = event.subject
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(palette.textPrimary)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }

        val line2Text = buildString {
            append(timeText)
            if (event.location.isNotBlank()) {
                append("  ")
                append(event.location)
            }
        }
        val subTv = TextView(this).apply {
            text = line2Text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTextColor(palette.textSecondary)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(5), 0, 0)
        }
        textCol.addView(titleTv)
        textCol.addView(subTv)

        val who = PeopleWatchTimeline.briefPeopleLabel(people)
        if (who.isNotEmpty()) {
            textCol.addView(TextView(this).apply {
                text = who
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTextColor(palette.textMuted)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(3), 0, 0)
            })
        }

        card.addView(bar)
        card.addView(textCol)
        return card
    }

    private fun renderAllDayBanner(allDay: List<SecondaryEvent>) {
        allDayContainer.removeAllViews()
        if (allDay.isEmpty()) {
            allDayContainer.visibility = View.GONE
            return
        }
        allDayContainer.visibility = View.VISIBLE
        for (event in allDay) {
            val people = PeopleWatchTimeline.extractPeople(event)
            val colorPair = palette.eventPalettes[
                PeopleWatchTimeline.colorIndexFor(
                    people.organizer.ifBlank { event.subject },
                    palette.eventPalettes.size,
                ),
            ]
            val card = TextView(this).apply {
                text = "全天  ${event.subject}"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTypeface(null, Typeface.BOLD)
                setTextColor(colorPair.text)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(10), dp(6), dp(10), dp(6))
                background = roundedRect(colorPair.fill, dp(8).toFloat(), colorPair.accent, dp(1))
                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                )
                lp.bottomMargin = dp(4)
                layoutParams = lp
                setOnClickListener { showEventDetail(event) }
            }
            allDayContainer.addView(card)
        }
    }

    private fun scrollTimelineToBestHour(blocks: List<TimelineBlock>, isToday: Boolean) {
        val targetMinute = when {
            isToday -> {
                val nowMin = LocalTime.now(zone).let { it.hour * 60 + it.minute }
                val nextUpcoming = blocks.firstOrNull { it.endMinute >= nowMin }
                if (nextUpcoming != null && nextUpcoming.startMinute > nowMin + 120) {
                    (nextUpcoming.startMinute - 45).coerceAtLeast(0)
                } else {
                    (nowMin - 60).coerceAtLeast(0)
                }
            }
            blocks.isNotEmpty() -> (blocks.minOf { it.startMinute } - 45).coerceAtLeast(0)
            else -> 8 * 60
        }
        timelineScroll.post {
            timelineScroll.scrollTo(0, timelineView.yForMinute(targetMinute))
        }
    }

    private fun showEventDetail(event: SecondaryEvent) {
        val timeRange = PeopleWatchTimeline.formatTimeRange(event, zone)
        val dateLabel = Instant.ofEpochMilli(event.startMillis)
            .atZone(zone)
            .toLocalDate()
            .let { "${it.format(DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.ROOT))} 周${weekdayLabel(it.dayOfWeek)}" }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(6))
        }
        val bodyText = buildString {
            appendLine("时间：$dateLabel  $timeRange")
            if (event.calendarName.isNotBlank()) appendLine("来源：${event.calendarName}")
            if (event.location.isNotBlank()) appendLine("地点：${event.location}")
            if (event.description.isNotBlank()) {
                appendLine()
                append(event.description)
            }
        }.trim()
        content.addView(TextView(this).apply {
            text = bodyText
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextIsSelectable(true)
            setLineSpacing(dp(3).toFloat(), 1f)
        })
        val scroll = ScrollView(this).apply { addView(content) }
        val builder = AlertDialog.Builder(this)
            .setTitle(event.subject)
            .setView(scroll)
            .setPositiveButton("关闭", null)
        if (event.joinUrl.isNotBlank()) {
            builder.setNeutralButton("Join Link") { _, _ ->
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(event.joinUrl))) }
                    .onFailure { toast("无法打开会议链接") }
            }
        }
        builder.show()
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
    private fun formatMonthDay(d: LocalDate): String = "${d.monthValue}月${d.dayOfMonth}日"
    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun weekdayLabel(dow: DayOfWeek): String = when (dow) {
        DayOfWeek.MONDAY -> "一"
        DayOfWeek.TUESDAY -> "二"
        DayOfWeek.WEDNESDAY -> "三"
        DayOfWeek.THURSDAY -> "四"
        DayOfWeek.FRIDAY -> "五"
        DayOfWeek.SATURDAY -> "六"
        DayOfWeek.SUNDAY -> "日"
    }

    companion object {
        const val EXTRA_DATE = "pw_date"
        const val EXTRA_EVENT_KEY = "pw_event_key"
    }
}

internal data class EventColorPair(val fill: Int, val accent: Int, val text: Int, val subText: Int)

internal data class UiPalette(
    val isNight: Boolean,
    val bg: Int,
    val cardBg: Int,
    val chipBg: Int,
    val fabBg: Int,
    val divider: Int,
    val halfHourLine: Int,
    val textPrimary: Int,
    val textSecondary: Int,
    val textMuted: Int,
    val todayBlue: Int,
    val selectedDayCircle: Int,
    val selectedDayText: Int,
    val eventDot: Int,
    val nowLine: Int,
    val eventPalettes: List<EventColorPair>,
) {
    companion object {
        fun from(context: Context): UiPalette {
            val night = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
            return if (night) {
                UiPalette(
                    isNight = true,
                    bg = 0xFF0A0B0D.toInt(),
                    cardBg = 0xFF202226.toInt(),
                    chipBg = 0xFF1F2229.toInt(),
                    fabBg = 0xFF272B34.toInt(),
                    divider = 0xFF2B2F38.toInt(),
                    halfHourLine = 0xFF1A1D24.toInt(),
                    textPrimary = 0xFFF3F4F6.toInt(),
                    textSecondary = 0xFFA1A7B3.toInt(),
                    textMuted = 0xFF707784.toInt(),
                    todayBlue = 0xFF4C8DFF.toInt(),
                    selectedDayCircle = 0xFF3E4554.toInt(),
                    selectedDayText = 0xFFFFFFFF.toInt(),
                    eventDot = 0xFF5375B8.toInt(),
                    nowLine = 0xFFEF4444.toInt(),
                    eventPalettes = listOf(
                        EventColorPair(0xFF132A3A.toInt(), 0xFF78A0DE.toInt(), 0xFFE0F2FE.toInt(), 0xFF93C5FD.toInt()),
                        EventColorPair(0xFF112D2B.toInt(), 0xFF2DD4BF.toInt(), 0xFFCCFBF1.toInt(), 0xFF99F6E4.toInt()),
                        EventColorPair(0xFF261E3A.toInt(), 0xFFA78BFA.toInt(), 0xFFEDE9FE.toInt(), 0xFFC4B5FD.toInt()),
                        EventColorPair(0xFF332414.toInt(), 0xFFFB923C.toInt(), 0xFFFFEDD5.toInt(), 0xFFFDBA74.toInt()),
                        EventColorPair(0xFF172D1F.toInt(), 0xFF4ADE80.toInt(), 0xFFDCFCE7.toInt(), 0xFF86EFAC.toInt()),
                        EventColorPair(0xFF341A29.toInt(), 0xFFF472B6.toInt(), 0xFFFCE7F3.toInt(), 0xFFF9A8D4.toInt()),
                        EventColorPair(0xFF2E2A14.toInt(), 0xFFFACC15.toInt(), 0xFFFEF9C3.toInt(), 0xFFFDE047.toInt()),
                        EventColorPair(0xFF1E2638.toInt(), 0xFF818CF8.toInt(), 0xFFE0E7FF.toInt(), 0xFFA5B4FC.toInt()),
                    ),
                )
            } else {
                UiPalette(
                    isNight = false,
                    bg = 0xFFF5F6F8.toInt(),
                    cardBg = 0xFFFFFFFF.toInt(),
                    chipBg = 0xFFE5E7EB.toInt(),
                    fabBg = 0xFFFFFFFF.toInt(),
                    divider = 0xFFE2E8F0.toInt(),
                    halfHourLine = 0xFFF1F5F9.toInt(),
                    textPrimary = 0xFF0F172A.toInt(),
                    textSecondary = 0xFF475569.toInt(),
                    textMuted = 0xFF94A3B8.toInt(),
                    todayBlue = 0xFF2563EB.toInt(),
                    selectedDayCircle = 0xFF2563EB.toInt(),
                    selectedDayText = 0xFFFFFFFF.toInt(),
                    eventDot = 0xFF60A5FA.toInt(),
                    nowLine = 0xFFEF4444.toInt(),
                    eventPalettes = listOf(
                        EventColorPair(0xFFE0F2FE.toInt(), 0xFF0284C7.toInt(), 0xFF0C4A6E.toInt(), 0xFF0369A1.toInt()),
                        EventColorPair(0xFFCCFBF1.toInt(), 0xFF0D9488.toInt(), 0xFF134E4A.toInt(), 0xFF0F766E.toInt()),
                        EventColorPair(0xFFEDE9FE.toInt(), 0xFF7C3AED.toInt(), 0xFF4C1D95.toInt(), 0xFF6D28D9.toInt()),
                        EventColorPair(0xFFFFEDD5.toInt(), 0xFFEA580C.toInt(), 0xFF7C2D12.toInt(), 0xFFC2410C.toInt()),
                        EventColorPair(0xFFDCFCE7.toInt(), 0xFF16A34A.toInt(), 0xFF14532D.toInt(), 0xFF15803D.toInt()),
                        EventColorPair(0xFFFCE7F3.toInt(), 0xFFDB2777.toInt(), 0xFF831843.toInt(), 0xFFBE185D.toInt()),
                        EventColorPair(0xFFFEF9C3.toInt(), 0xFFCA8A04.toInt(), 0xFF713F12.toInt(), 0xFFA16207.toInt()),
                        EventColorPair(0xFFE0E7FF.toInt(), 0xFF4F46E5.toInt(), 0xFF312E81.toInt(), 0xFF4338CA.toInt()),
                    ),
                )
            }
        }
    }
}

private class HourlyTimelineView(
    context: Context,
    private val palette: UiPalette,
    private val onBlockClick: (SecondaryEvent) -> Unit,
) : ViewGroup(context) {
    private val density = resources.displayMetrics.density
    private val hourHeightPx = (HOUR_HEIGHT_DP * density).toInt()
    private val gutterPx = (52 * density).toInt()
    private val topPadPx = (14 * density).toInt()
    private val bottomPadPx = (24 * density).toInt()
    private val rightPadPx = (10 * density).toInt()
    private val gapPx = (3 * density).toInt()
    private val minCardHeightPx = (26 * density).toInt()

    private val hourLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = palette.divider
        strokeWidth = 1f * density
    }
    private val halfHourLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = palette.halfHourLine
        strokeWidth = 1f * density
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = palette.textMuted
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 11f, resources.displayMetrics)
        textAlign = Paint.Align.RIGHT
    }
    private val nowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = palette.nowLine
        strokeWidth = 1.8f * density
    }

    private var blocks: List<TimelineBlock> = emptyList()
    private var showNowIndicator: Boolean = false

    init {
        setWillNotDraw(false)
    }

    fun setAgenda(items: List<TimelineBlock>, isToday: Boolean) {
        blocks = items
        showNowIndicator = isToday
        removeAllViews()
        for (block in items) {
            addView(buildCardView(block))
        }
        requestLayout()
        invalidate()
    }

    fun yForMinute(minute: Int): Int =
        topPadPx + (minute.coerceIn(0, PeopleWatchTimeline.MINUTES_PER_DAY) * hourHeightPx) / 60

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val totalHeight = topPadPx + hourHeightPx * 24 + bottomPadPx
        val contentWidth = (width - gutterPx - rightPadPx).coerceAtLeast(1)

        for (i in 0 until childCount) {
            val child = getChildAt(i)
            val block = blocks[i]
            val colWidth = contentWidth.toFloat() / block.columnCount
            val w = (colWidth * block.columnSpan - gapPx).toInt().coerceAtLeast(1)
            val top = yForMinute(block.startMinute)
            val bottom = maxOf(top + minCardHeightPx, yForMinute(block.endMinute)) - gapPx
            val h = (bottom - top).coerceAtLeast(minCardHeightPx)
            child.measure(
                MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY),
            )
        }
        setMeasuredDimension(width, totalHeight)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val contentWidth = (r - l - gutterPx - rightPadPx).coerceAtLeast(1)
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            val block = blocks[i]
            val colWidth = contentWidth.toFloat() / block.columnCount
            val left = gutterPx + (colWidth * block.columnIndex).toInt()
            val top = yForMinute(block.startMinute)
            val right = left + child.measuredWidth
            val bottom = top + child.measuredHeight
            child.layout(left, top, right, bottom)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val rightEdge = (width - rightPadPx).toFloat()
        val labelX = (gutterPx - 8 * density)
        val textOffsetY = (labelPaint.descent() + labelPaint.ascent()) / 2f
        for (hour in 0..24) {
            val y = (topPadPx + hour * hourHeightPx).toFloat()
            canvas.drawLine(gutterPx.toFloat(), y, rightEdge, y, hourLinePaint)
            if (hour < 24) {
                canvas.drawText(String.format(Locale.ROOT, "%02d:00", hour), labelX, y - textOffsetY, labelPaint)
                val halfY = y + hourHeightPx / 2f
                canvas.drawLine(gutterPx.toFloat(), halfY, rightEdge, halfY, halfHourLinePaint)
            }
        }
        if (showNowIndicator) {
            val now = LocalTime.now(ZoneId.systemDefault())
            val y = yForMinute(now.hour * 60 + now.minute).toFloat()
            canvas.drawCircle(gutterPx.toFloat(), y, 3.8f * density, nowPaint)
            canvas.drawLine(gutterPx.toFloat(), y, rightEdge, y, nowPaint)
        }
    }

    private fun buildCardView(block: TimelineBlock): View {
        val colorPair = palette.eventPalettes[block.colorIndex % palette.eventPalettes.size]
        val durationMin = (block.endMinute - block.startMinute).coerceAtLeast(1)
        val denseCols = block.columnCount >= 3

        val card = TimelineCardView(context, colorPair.fill, colorPair.accent, density).apply {
            orientation = LinearLayout.VERTICAL
            val hPad = (if (denseCols) 6 else 8) * density
            val vPad = (if (durationMin <= 30) 3 else 5) * density
            setPadding((hPad + 3.5f * density).toInt(), vPad.toInt(), hPad.toInt(), vPad.toInt())
            setOnClickListener { onBlockClick(block.event) }
        }

        val titleTv = TextView(context).apply {
            text = block.event.subject
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (denseCols) 11.5f else 12.5f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(colorPair.text)
            maxLines = when {
                durationMin < 40 -> 1
                durationMin < 75 -> 2
                else -> 3
            }
            ellipsize = TextUtils.TruncateAt.END
        }
        card.addView(titleTv)

        if (durationMin >= 35) {
            val zone = ZoneId.systemDefault()
            val timeStr = PeopleWatchTimeline.formatTimeRange(block.event, zone)
            val who = PeopleWatchTimeline.briefPeopleLabel(block.people)
            val meta = if (who.isNotEmpty()) "$timeStr · $who" else timeStr
            card.addView(TextView(context).apply {
                text = meta
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (denseCols) 10f else 11f)
                setTextColor(colorPair.subText)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, (1.5f * density).toInt(), 0, 0)
            })
        }

        if (durationMin >= 60 && block.event.location.isNotBlank() && !denseCols) {
            card.addView(TextView(context).apply {
                text = block.event.location
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                setTextColor(colorPair.subText)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, (1.5f * density).toInt(), 0, 0)
            })
        }
        return card
    }

    private companion object {
        const val HOUR_HEIGHT_DP = 64
    }
}

private class TimelineCardView(
    context: Context,
    fillColor: Int,
    accentColor: Int,
    private val density: Float,
) : LinearLayout(context) {
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fillColor }
    private val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accentColor }
    private val rect = RectF()
    private val accentRect = RectF()
    private val radius = 7f * density
    private val accentWidth = 3.5f * density

    init {
        setWillNotDraw(false)
    }

    override fun onDraw(canvas: Canvas) {
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        canvas.drawRoundRect(rect, radius, radius, fillPaint)
        accentRect.set(0f, 0f, accentWidth, height.toFloat())
        canvas.drawRoundRect(accentRect, accentWidth / 2f, accentWidth / 2f, accentPaint)
        super.onDraw(canvas)
    }
}
