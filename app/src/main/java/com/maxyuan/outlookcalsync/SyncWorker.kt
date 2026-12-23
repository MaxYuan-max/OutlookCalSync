package com.maxyuan.outlookcalsync

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.IBinder
import android.os.PowerManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import org.json.JSONException
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

internal enum class SyncOutcome { SUCCESS, RETRY, FAILURE, SKIPPED }

class SyncWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result {
        // 老版本的任务没有标记，保守地按自动任务处理，防止升级后旧重试继续运行。
        val automatic = inputData.getBoolean(AUTOMATIC, true)
        val fromWatchdog = inputData.getBoolean(WATCHDOG, false)
        val mailOnly = inputData.getBoolean(MAIL_ONLY, false)
        if (mailOnly) {
            return when (
                executeMailOnlySync(
                    appContext = applicationContext,
                    isStoppedCheck = { isStopped },
                )
            ) {
                SyncOutcome.SUCCESS, SyncOutcome.SKIPPED -> Result.success()
                SyncOutcome.RETRY -> Result.retry()
                SyncOutcome.FAILURE -> Result.failure()
            }
        }
        return when (
            executeSync(
                appContext = applicationContext,
                automatic = automatic,
                attempt = runAttemptCount,
                fromWatchdog = fromWatchdog,
                isStoppedCheck = { isStopped },
            )
        ) {
            SyncOutcome.SUCCESS, SyncOutcome.SKIPPED -> Result.success()
            SyncOutcome.RETRY -> Result.retry()
            SyncOutcome.FAILURE -> Result.failure()
        }
    }

    private data class CalendarFailure(val message: String, val needsUser: Boolean)

    companion object {
        private val syncLock = Mutex()
        private val selectionLock = Any()
        private const val PERIODIC = "outlook_periodic"
        private const val ONCE = "outlook_once"
        private const val MAIL_ONCE = "outlook_mail_once"
        private const val AUTO_ONCE = "outlook_auto_once"
        private const val AUTOMATIC = "automatic"
        private const val WATCHDOG = "watchdog"
        private const val MAIL_ONLY = "mail_only"

        private val net = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        internal suspend fun <T> withSyncLock(block: suspend () -> T): T = syncLock.withLock { block() }

        internal suspend fun executeMailOnlySync(
            appContext: Context,
            isStoppedCheck: () -> Boolean = { false },
        ): SyncOutcome = withContext(Dispatchers.IO) {
            val syncContext = currentCoroutineContext()
            syncLock.withLock {
                syncContext.ensureActive()
                val store = SecureStore(appContext)
                val checkCancelled = {
                    syncContext.ensureActive()
                    if (isStoppedCheck()) throw CancellationException("同步任务已取消")
                }
                val client = GraphClient(store, checkCancelled)
                val summary = MailSyncEngine.syncSelectedFolders(appContext, store, client, checkCancelled)
                if (!summary.attempted) SyncOutcome.SKIPPED
                else if (summary.failureText == null || summary.succeededFolders > 0) SyncOutcome.SUCCESS
                else SyncOutcome.FAILURE
            }
        }

        internal suspend fun executeSync(
            appContext: Context,
            automatic: Boolean,
            attempt: Int,
            fromWatchdog: Boolean,
            isStoppedCheck: () -> Boolean = { false },
        ): SyncOutcome = withContext(Dispatchers.IO) {
            // 手动和周期任务共享本地日历及令牌缓存，整个同步串行执行。
            val syncContext = currentCoroutineContext()
            syncLock.withLock {
                syncContext.ensureActive()
                val store = SecureStore(appContext)
                if (!AutoSyncPolicy.shouldRun(automatic, attempt, store.autoSync, store.intervalMinutes)) {
                    return@withLock SyncOutcome.SKIPPED
                }
                if (fromWatchdog) {
                    SyncAlarmScheduler.schedule(appContext, forceReset = false)
                    val activeMinutes = AutoSyncPolicy.activeIntervalMinutes(store.autoSync, store.intervalMinutes)
                    if (!AutoSyncPolicy.isWatchdogSyncDue(System.currentTimeMillis(), store.lastSyncAttemptMillis, activeMinutes)) {
                        return@withLock SyncOutcome.SKIPPED
                    }
                }
                store.lastSyncAttemptMillis = System.currentTimeMillis()
                runSync(appContext, store) {
                    syncContext.ensureActive()
                    if (isStoppedCheck()) throw CancellationException("同步任务已取消")
                }
            }
        }

        private fun runSync(appContext: Context, store: SecureStore, checkCancelled: () -> Unit): SyncOutcome {
            store.lastResult = "${now()} 同步中…"
            return try {
                checkCancelled()
                val client = GraphClient(store, checkCancelled)
                val token = client.accessToken()
                checkCancelled()
                val today = LocalDate.now(ZoneOffset.UTC)
                val back = store.windowBackDays
                val ahead = store.windowAheadDays
                val winStartInstant = today.minusDays(back.toLong()).atStartOfDay().toInstant(ZoneOffset.UTC)
                val winEndInstant = today.plusDays(ahead.toLong()).atStartOfDay().toInstant(ZoneOffset.UTC)
                val winStart = winStartInstant.toEpochMilli()
                val winEnd = winEndInstant.toEpochMilli()

                // 每次同步都重新列出日历, 以便发现新建的日历并按规则自动勾选。
                val calendars = client.fetchCalendars(token)
                // 列表为空时直接中止, 否则会把手机里已有事件全部删掉。
                if (calendars.isEmpty()) throw GraphException("账号下没有可访问的日历", needsUser = false)
                val selection = resolveAndSaveSelection(store, calendars)

                if (selection.selected.isEmpty()) {
                    val mailSummary = MailSyncEngine.syncSelectedFolders(appContext, store, client, checkCancelled)
                    val mailText = mailSuffix(mailSummary)
                    store.lastResult = "${now()} 未选择任何日历$mailText"
                    recordSuccess(appContext, store)
                    return SyncOutcome.SUCCESS
                }
                val rules = store.filterRules()
                val primaryEvents = ArrayList<OutlookEvent>()
                val primarySources = ArrayList<OutlookCalendar>()
                val secondaryEvents = ArrayList<SecondaryEvent>()
                val selectedSecondary = selection.selected.filter { !it.isDefault }
                val succeededSecondary = ArrayList<OutlookCalendar>()
                val skipped = HashMap<String, Int>()
                val succeededSources = ArrayList<OutlookCalendar>()
                val failures = ArrayList<CalendarFailure>()
                for (cal in selection.selected) {
                    checkCancelled()
                    try {
                        val fetched = client.fetchEvents(
                            token, cal.id, winStartInstant, winEndInstant, cal.displayName, cal.isDefault,
                        )
                        succeededSources += cal
                        if (cal.isDefault) {
                            primarySources += cal
                            for (event in fetched) {
                                val reason = rules.reason(event, isDefaultCalendar = true)
                                if (reason == null) {
                                    primaryEvents += event
                                } else {
                                    skipped[reason] = (skipped[reason] ?: 0) + 1
                                }
                            }
                        } else {
                            succeededSecondary += cal
                            for (event in fetched) {
                                secondaryEvents += SecondaryCalendarPolicy.fromOutlookEvent(event, cal.displayName)
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: GraphException) {
                        if (e.statusCode == 401) throw e
                        failures += CalendarFailure(e.message ?: "读取日历「${cal.displayName}」失败", e.needsUser)
                    } catch (e: Exception) {
                        val detail = if (e is JSONException) "服务返回的数据格式异常" else "${e.javaClass.simpleName}: ${e.message}"
                        failures += CalendarFailure("读取日历「${cal.displayName}」失败: $detail", needsUser = false)
                    }
                }
                if (succeededSources.isEmpty()) {
                    val msg = failures.joinToString("; ") { it.message }
                    throw GraphException(msg, needsUser = failures.any { it.needsUser })
                }
                checkCancelled()
                val writer = CalendarWriter(appContext, store)
                val s = if (primarySources.isNotEmpty()) {
                    writer.sync(primarySources, primaryEvents, winStart, winEnd)
                } else {
                    SyncStats(0, 0, 0, 0)
                }
                // 非主日历仅缓存在 App 内查看，同步时自动移除系统日历中遗留的非主日历副本。
                val cleanedNonPrimary = writer.deleteNonPrimaryCalendars()
                if (primarySources.isNotEmpty()) {
                    MeetingReminderScheduler.updateFromSync(appContext, primaryEvents, store)
                }
                val previousSecondary = SecondaryCalendarStore.load(appContext)
                val nextSnapshot = SecondaryCalendarPolicy.mergeSnapshot(
                    previous = previousSecondary,
                    selectedSecondary = selectedSecondary,
                    succeededSecondary = succeededSecondary,
                    fetchedEvents = secondaryEvents,
                    nowMillis = System.currentTimeMillis(),
                )
                SecondaryCalendarStore.save(appContext, nextSnapshot)
                store.secondaryCacheUpdatedAt = nextSnapshot.updatedAtMillis
                PeopleWatchWidgetProvider.refreshAll(appContext)

                val mailSummary = MailSyncEngine.syncSelectedFolders(appContext, store, client, checkCancelled)
                val mailText = mailSuffix(mailSummary)

                val filterText = if (skipped.isEmpty()) "" else
                    ", 已过滤 ${skipped.values.sum()} (拒绝 ${skipped["declined"] ?: 0}/外出 ${skipped["oof"] ?: 0}/" +
                        "空闲 ${skipped["free"] ?: 0}/时段 ${skipped["window"] ?: 0})"
                val secondaryText = if (selectedSecondary.isEmpty()) "" else
                    ", People Watch 缓存 ${nextSnapshot.events.size} 条"
                val cleanedText = if (cleanedNonPrimary > 0) ", 已从系统日历移除 $cleanedNonPrimary 个非主日历" else ""
                if (failures.isNotEmpty()) {
                    val failSummary = failures.joinToString("; ") { it.message }
                    val needsUser = failures.any { it.needsUser }
                    store.lastResult = "${now()} 部分成功 (${succeededSources.size}/${selection.selected.size} 个日历): " +
                        "主日历写入 ${primaryEvents.size} 条 (新增 ${s.added}/更新 ${s.updated}/删除 ${s.deleted}/无变化 ${s.unchanged})$filterText$secondaryText$cleanedText$mailText; " +
                        "失败: $failSummary"
                    recordFailure(appContext, store, needsUser, failSummary)
                    return if (needsUser) SyncOutcome.FAILURE else retryIfEnabled(store)
                }
                val calPrefix = if (succeededSources.size > 1) "${succeededSources.size} 个日历, " else ""
                store.lastResult = "${now()} 成功: ${calPrefix}主日历写入 ${primaryEvents.size} 条, 新增 ${s.added}, 更新 ${s.updated}, " +
                    "删除 ${s.deleted}, 无变化 ${s.unchanged}$filterText$secondaryText$cleanedText$mailText"
                recordSuccess(appContext, store)
                SyncOutcome.SUCCESS
            } catch (e: CancellationException) {
                store.lastResult = "${now()} 同步已取消"
                throw e
            } catch (e: GraphException) {
                if (e.statusCode == 401) GraphClient.clearTokenCache()
                val msg = e.message ?: "未知错误"
                store.lastResult = "${now()} 失败: $msg"
                recordFailure(appContext, store, e.needsUser, msg)
                // 需要用户处理的错误重试没有意义; 暂时性错误交给退避重试
                if (e.needsUser) SyncOutcome.FAILURE else retryIfEnabled(store)
            } catch (e: SecurityException) {
                val msg = "没有日历权限, 请打开 App 授权"
                store.lastResult = "${now()} 失败: $msg"
                recordFailure(appContext, store, true, msg)
                SyncOutcome.FAILURE
            } catch (e: Exception) {
                // 网络不通、超时等, 视为暂时性
                // JSON 解析异常可能在 message 里带原始响应，不持久化其内容。
                val msg = if (e is JSONException) "服务返回的数据格式异常" else "${e.javaClass.simpleName}: ${e.message}"
                store.lastResult = "${now()} 失败: $msg"
                recordFailure(appContext, store, false, msg)
                retryIfEnabled(store)
            }
        }

        private fun retryIfEnabled(store: SecureStore): SyncOutcome =
            if (AutoSyncPolicy.shouldRetry(store.autoSync, store.intervalMinutes)) SyncOutcome.RETRY else SyncOutcome.FAILURE

        private fun recordSuccess(appContext: Context, store: SecureStore) {
            val (decision, next) = FailurePolicy.onSuccess(store.failureState)
            store.failureState = next
            if (decision is Decision.ClearNotification) Notifier.clear(appContext)
        }

        private fun recordFailure(appContext: Context, store: SecureStore, needsUser: Boolean, msg: String) {
            val (decision, next) = FailurePolicy.onFailure(store.failureState, needsUser, msg)
            store.failureState = next
            if (decision is Decision.Notify) Notifier.showFailure(appContext, needsUser, msg)
        }

        private fun mailSuffix(summary: MailSyncSummary): String {
            if (!summary.attempted) return ""
            return if (summary.failureText != null && summary.succeededFolders == 0) {
                ", 邮件同步失败"
            } else if (summary.failureText != null) {
                ", 邮件部分成功 (${summary.succeededFolders}/${summary.totalFolders} 目录, ${summary.totalCached} 封)"
            } else {
                ", 邮件 ${summary.totalCached} 封 (未读 ${summary.unreadCount})"
            }
        }

        private fun now() = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date())

        internal fun resolveAndSaveSelection(
            store: SecureStore,
            calendars: List<OutlookCalendar>,
        ): CalendarSelection.Result = synchronized(selectionLock) {
            val selection = CalendarSelection.resolve(calendars, store.selectedCalendarIds, store.knownCalendarIds)
            store.selectedCalendarIds = selection.selectedIds
            store.knownCalendarIds = selection.knownIds
            selection
        }

        internal fun updateSelectedCalendar(store: SecureStore, calendarId: String, checked: Boolean): Set<String> =
            synchronized(selectionLock) {
                val cur = store.selectedCalendarIds.toMutableSet()
                if (checked) cur += calendarId else cur -= calendarId
                store.selectedCalendarIds = cur
                cur
            }

        fun setInterval(ctx: Context, minutes: Int) {
            if (AutoSyncPolicy.normalizeInterval(minutes) == AutoSyncPolicy.NONE) {
                cancel(ctx)
            } else {
                SecureStore(ctx).setSyncInterval(minutes)
                schedule(ctx)
            }
        }

        fun schedule(ctx: Context) {
            val store = SecureStore(ctx)
            val minutes = AutoSyncPolicy.activeIntervalMinutes(store.autoSync, store.intervalMinutes)
            if (minutes == AutoSyncPolicy.NONE) {
                cancel(ctx)
                return
            }
            SyncAlarmScheduler.schedule(ctx, forceReset = true)
            enqueuePeriodicWatchdog(ctx, minutes, ExistingPeriodicWorkPolicy.UPDATE)
        }

        fun ensureScheduled(ctx: Context) {
            val store = SecureStore(ctx)
            val minutes = AutoSyncPolicy.activeIntervalMinutes(store.autoSync, store.intervalMinutes)
            if (minutes == AutoSyncPolicy.NONE) return
            SyncAlarmScheduler.schedule(ctx, forceReset = false)
            enqueuePeriodicWatchdog(ctx, minutes, ExistingPeriodicWorkPolicy.KEEP)
        }

        private fun enqueuePeriodicWatchdog(ctx: Context, minutes: Int, policy: ExistingPeriodicWorkPolicy) {
            val req = PeriodicWorkRequestBuilder<SyncWorker>(minutes.toLong(), TimeUnit.MINUTES)
                .setConstraints(net)
                .setInputData(workDataOf(AUTOMATIC to true, WATCHDOG to true))
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(PERIODIC, policy, req)
        }

        fun syncNow(ctx: Context) {
            val req = OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(net)
                .setInputData(workDataOf(AUTOMATIC to false, WATCHDOG to false))
                .build()
            WorkManager.getInstance(ctx).enqueueUniqueWork(ONCE, ExistingWorkPolicy.REPLACE, req)
        }

        fun syncMailNow(ctx: Context) {
            val req = OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(net)
                .setInputData(workDataOf(AUTOMATIC to false, WATCHDOG to false, MAIL_ONLY to true))
                .build()
            WorkManager.getInstance(ctx).enqueueUniqueWork(MAIL_ONCE, ExistingWorkPolicy.REPLACE, req)
        }

        internal fun enqueueAutomaticOnce(ctx: Context) {
            val req = OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(net)
                .setInputData(workDataOf(AUTOMATIC to true, WATCHDOG to false))
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(ctx).enqueueUniqueWork(AUTO_ONCE, ExistingWorkPolicy.REPLACE, req)
        }

        fun cancel(ctx: Context) {
            SecureStore(ctx).setSyncInterval(AutoSyncPolicy.NONE)
            SyncAlarmScheduler.cancel(ctx)
            ctx.stopService(Intent(ctx, BackgroundSyncService::class.java))
            val wm = WorkManager.getInstance(ctx)
            wm.cancelUniqueWork(PERIODIC)
            wm.cancelUniqueWork(ONCE)
            wm.cancelUniqueWork(AUTO_ONCE)
        }
    }
}

internal object SyncAlarmScheduler {
    const val ACTION_ALARM_SYNC = "com.maxyuan.outlookcalsync.ACTION_ALARM_SYNC"
    const val EXTRA_IS_RETRY = "is_retry"
    private const val PERIODIC_ALARM_REQUEST = 1230
    private const val RETRY_ALARM_REQUEST = 1231

    fun schedule(context: Context, forceReset: Boolean) {
        val store = SecureStore(context)
        val minutes = AutoSyncPolicy.activeIntervalMinutes(store.autoSync, store.intervalMinutes)
        if (minutes == AutoSyncPolicy.NONE) {
            cancel(context)
            return
        }
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        val triggerAt = AutoSyncPolicy.nextAlarmTriggerMillis(
            nowMillis = System.currentTimeMillis(),
            intervalMinutes = minutes,
            existingTriggerMillis = store.nextSyncAlarmMillis,
            forceReset = forceReset,
        ) ?: return
        store.nextSyncAlarmMillis = triggerAt
        val pi = PendingIntent.getBroadcast(
            context,
            PERIODIC_ALARM_REQUEST,
            Intent(context, SyncAlarmReceiver::class.java).setAction(ACTION_ALARM_SYNC).putExtra(EXTRA_IS_RETRY, false),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        scheduleExactOrIdle(context, am, triggerAt, pi)
    }

    fun scheduleRetry(context: Context) {
        val store = SecureStore(context)
        val minutes = AutoSyncPolicy.activeIntervalMinutes(store.autoSync, store.intervalMinutes)
        if (minutes == AutoSyncPolicy.NONE) return
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        val triggerAt = System.currentTimeMillis() + AutoSyncPolicy.TRANSIENT_RETRY_DELAY_MS
        val pi = PendingIntent.getBroadcast(
            context,
            RETRY_ALARM_REQUEST,
            Intent(context, SyncAlarmReceiver::class.java).setAction(ACTION_ALARM_SYNC).putExtra(EXTRA_IS_RETRY, true),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        scheduleExactOrIdle(context, am, triggerAt, pi)
    }

    fun cancel(context: Context) {
        SecureStore(context).nextSyncAlarmMillis = 0L
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        for (req in listOf(PERIODIC_ALARM_REQUEST, RETRY_ALARM_REQUEST)) {
            PendingIntent.getBroadcast(
                context,
                req,
                Intent(context, SyncAlarmReceiver::class.java).setAction(ACTION_ALARM_SYNC),
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
            )?.let { am.cancel(it); it.cancel() }
        }
    }

    private fun scheduleExactOrIdle(context: Context, am: AlarmManager, triggerAtMillis: Long, pi: PendingIntent) {
        if (MeetingReminderScheduler.canScheduleExactAlarms(context)) {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pi)
        } else {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pi)
        }
    }
}

class SyncAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != SyncAlarmScheduler.ACTION_ALARM_SYNC) return
        val store = SecureStore(context)
        val minutes = AutoSyncPolicy.activeIntervalMinutes(store.autoSync, store.intervalMinutes)
        if (minutes == AutoSyncPolicy.NONE) {
            SyncAlarmScheduler.cancel(context)
            return
        }
        val isRetry = intent.getBooleanExtra(SyncAlarmScheduler.EXTRA_IS_RETRY, false)
        if (!isRetry) {
            SyncAlarmScheduler.schedule(context, forceReset = true)
        }
        val svcIntent = Intent(context, BackgroundSyncService::class.java)
            .putExtra(SyncAlarmScheduler.EXTRA_IS_RETRY, isRetry)
        runCatching { context.startService(svcIntent) }
            .onFailure { SyncWorker.enqueueAutomaticOnce(context) }
    }
}

class BackgroundSyncService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val isRetry = intent?.getBooleanExtra(SyncAlarmScheduler.EXTRA_IS_RETRY, false) ?: false
        if (activeJob?.isActive == true) return START_NOT_STICKY

        acquireWakeLock()
        activeJob = scope.launch {
            try {
                if (!hasNetwork()) {
                    SyncWorker.enqueueAutomaticOnce(applicationContext)
                    return@launch
                }
                val outcome = SyncWorker.executeSync(
                    appContext = applicationContext,
                    automatic = true,
                    attempt = if (isRetry) 1 else 0,
                    fromWatchdog = false,
                    isStoppedCheck = { !activeJob!!.isActive },
                )
                if (outcome == SyncOutcome.RETRY && !isRetry) {
                    val store = SecureStore(applicationContext)
                    val minutes = AutoSyncPolicy.activeIntervalMinutes(store.autoSync, store.intervalMinutes)
                    if (minutes * 60_000L > AutoSyncPolicy.TRANSIENT_RETRY_DELAY_MS + 60_000L) {
                        SyncAlarmScheduler.scheduleRetry(applicationContext)
                    }
                }
            } finally {
                releaseWakeLock()
                stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        activeJob?.cancel()
        scope.cancel()
        releaseWakeLock()
        super.onDestroy()
    }

    private fun hasNetwork(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return true
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun acquireWakeLock() {
        releaseWakeLock()
        val pm = getSystemService(PowerManager::class.java) ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:bg_sync").apply {
            setReferenceCounted(false)
            acquire(WAKE_LOCK_TIMEOUT_MS)
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    private companion object {
        const val WAKE_LOCK_TIMEOUT_MS = 90_000L
    }
}
