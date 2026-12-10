package com.maxyuan.outlookcalsync

/** 0 表示仅手动同步，不能被 WorkManager 的 15 分钟下限改回定时任务。 */
object AutoSyncPolicy {
    const val NONE = 0
    private const val MIN_INTERVAL_MINUTES = 15
    private const val OVERDUE_CATCHUP_DELAY_MS = 30_000L
    private const val KEEP_EXISTING_MIN_LEAD_MS = 15_000L
    private const val KEEP_EXISTING_MAX_DRIFT_MS = 60_000L
    const val TRANSIENT_RETRY_DELAY_MS = 3 * 60_000L

    fun normalizeInterval(minutes: Int): Int =
        if (minutes <= NONE) NONE else minutes.coerceAtLeast(MIN_INTERVAL_MINUTES)

    fun activeIntervalMinutes(autoSync: Boolean, intervalMinutes: Int): Int =
        if (autoSync) normalizeInterval(intervalMinutes) else NONE

    fun shouldRun(
        automatic: Boolean,
        attempt: Int,
        autoSync: Boolean,
        intervalMinutes: Int,
    ): Boolean =
        (!automatic && attempt == 0) || shouldRetry(autoSync, intervalMinutes)

    /** 仅手动模式下不把失败的一次性任务交给 WorkManager 自动重试。 */
    fun shouldRetry(autoSync: Boolean, intervalMinutes: Int): Boolean =
        activeIntervalMinutes(autoSync, intervalMinutes) != NONE

    /**
     * 计算下一次精准闹钟触发时间：
     * - `forceReset=true`（改间隔或刚跑完一轮）：`now + interval`；
     * - `forceReset=false`（恢复调度）：若已有合理的未来时间则沿用，若已过期则 30 秒后补跑。
     */
    fun nextAlarmTriggerMillis(
        nowMillis: Long,
        intervalMinutes: Int,
        existingTriggerMillis: Long,
        forceReset: Boolean,
    ): Long? {
        val active = normalizeInterval(intervalMinutes)
        if (active == NONE) return null
        val intervalMs = active * 60_000L
        if (forceReset || existingTriggerMillis <= 0L) return nowMillis + intervalMs
        if (existingTriggerMillis <= nowMillis) return nowMillis + OVERDUE_CATCHUP_DELAY_MS
        if (existingTriggerMillis >= nowMillis + KEEP_EXISTING_MIN_LEAD_MS &&
            existingTriggerMillis <= nowMillis + intervalMs + KEEP_EXISTING_MAX_DRIFT_MS
        ) {
            return existingTriggerMillis
        }
        return nowMillis + intervalMs
    }

    /** 兜底 WorkManager 触发时判断是否已在近期由精准闹钟同步过，避免重复请求。 */
    fun isWatchdogSyncDue(nowMillis: Long, lastAttemptMillis: Long, intervalMinutes: Int): Boolean {
        val active = normalizeInterval(intervalMinutes)
        if (active == NONE) return false
        if (lastAttemptMillis <= 0L) return true
        val minGapMs = (active * 60_000L * 4L) / 5L
        return nowMillis - lastAttemptMillis >= minGapMs
    }
}
