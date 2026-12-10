package com.maxyuan.outlookcalsync

import java.security.MessageDigest

internal data class LocalCalendarTarget(val name: String, val displayName: String, val color: Int)

internal data class ParsedSyncKey(val sourceHash: String?, val iCalUId: String, val startMillis: Long)

/** 与 1.21/1.22 的导入键保持一致，已导入的事件才能按来源迁移。 */
internal fun sourceCalendarHash(id: String): String =
    MessageDigest.getInstance("SHA-256").digest(id.toByteArray(Charsets.UTF_8))
        .take(8).joinToString("") { "%02x".format(it) }

internal fun eventSyncKey(event: OutlookEvent): String =
    "${event.calHash}|${event.iCalUId}|${event.startMillis}"

internal fun parseSyncKey(key: String): ParsedSyncKey? {
    val first = key.indexOf('|')
    val last = key.lastIndexOf('|')
    if (first <= 0) return null
    val start = key.substring(last + 1).toLongOrNull() ?: return null
    if (first == last) return ParsedSyncKey(null, key.substring(0, first), start)
    if (last <= first + 1) return null
    return ParsedSyncKey(key.substring(0, first), key.substring(first + 1, last), start)
}

internal fun isCategoryCalendarName(name: String): Boolean =
    name.contains("_category_") ||
        (name.startsWith("${Buckets.BASE_NAME}_") && !name.startsWith("${Buckets.BASE_NAME}_source_"))

internal fun sourceHashFromCalendarName(name: String): String? {
    val prefix = "${Buckets.BASE_NAME}_source_"
    if (!name.startsWith(prefix)) return null
    return name.removePrefix(prefix).substringBefore("_category_").takeIf { it.isNotEmpty() }
}

internal fun isPrimaryLocalCalendarName(name: String): Boolean =
    sourceHashFromCalendarName(name) == null

/** 先按 Outlook 日历 ID 隔离，再按需在各自来源内按分类拆分。 */
internal class CalendarRouting(
    sources: List<OutlookCalendar>,
    events: List<OutlookEvent>,
    splitByCategory: Boolean,
) {
    private data class SourceRoute(
        val base: LocalCalendarTarget,
        val categoryTargets: Map<String, LocalCalendarTarget>,
    )

    private val distinctSources = sources.distinctBy { it.id }
    private val sourcesByHash = distinctSources.associateBy { sourceCalendarHash(it.id) }
    private val primaryHash = sourcesByHash.entries.singleOrNull { it.value.isDefault }?.key
    private val eventsBySource = events.groupBy { it.calHash }

    init {
        check(sourcesByHash.size == distinctSources.size) { "来源日历标识冲突，未写入日历" }
        check(eventsBySource.keys.all { it in sourcesByHash }) { "事件的来源日历不明，未写入日历" }
    }

    private val routes = sourcesByHash.mapValues { (hash, source) ->
        val sourceLabel = "Outlook · ${source.displayName.take(Buckets.MAX_DISPLAY)}"
        val base = if (hash == primaryHash) {
            LocalCalendarTarget(Buckets.BASE_NAME, "Outlook", Buckets.colorFor(Buckets.DEFAULT))
        } else {
            LocalCalendarTarget("${Buckets.BASE_NAME}_source_$hash", sourceLabel, Buckets.colorFor(hash))
        }
        val categories = Buckets.allowedCategories(eventsBySource[hash].orEmpty(), splitByCategory)
        SourceRoute(base, categories.associateWith { category ->
            LocalCalendarTarget(
                name = "${base.name}_category_${sourceCalendarHash(category)}",
                displayName = "$sourceLabel · ${category.take(Buckets.MAX_DISPLAY)}",
                color = Buckets.colorFor("$hash|$category"),
            )
        })
    }

    // 即使一次同步没有可写事件，也为每个选中的来源提供一个独立日历。
    val targets = routes.values.flatMap { listOf(it.base) + it.categoryTargets.values }

    fun targetFor(event: OutlookEvent): LocalCalendarTarget {
        val route = routes.getValue(event.calHash)
        val bucket = Buckets.bucketOf(event, route.categoryTargets.keys)
        return route.categoryTargets[bucket] ?: route.base
    }

    fun baseTargetForKey(normalizedKey: String): LocalCalendarTarget? =
        parseSyncKey(normalizedKey)?.sourceHash?.let { routes[it]?.base }

    /**
     * 只对本次已读取的来源做更新和删除。1.19 写入时还没有来源前缀，
     * 那时只同步主日历，因此仅在主日历参与本轮同步时才识别这种旧键。
     */
    fun normalizeStoredKey(key: String): String? {
        val parsed = parseSyncKey(key) ?: return null
        if (parsed.sourceHash == null) return primaryHash?.let { "$it|$key" }
        return key.takeIf { parsed.sourceHash in routes }
    }
}
