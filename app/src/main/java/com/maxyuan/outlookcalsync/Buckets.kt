package com.maxyuan.outlookcalsync

/**
 * 单个来源日历内的分类规则与日历颜色。跨来源的隔离由 CalendarRouting 负责。
 * 日历的 NAME 必须稳定，以便复用已存在的本地日历。
 */
object Buckets {
    /** 未分类、分类超出上限、或未开启拆分时的归属。沿用旧日历名, 升级后不会重建日历。 */
    const val DEFAULT = ""

    internal const val BASE_NAME = "outlook_sync"
    internal const val MAX_DISPLAY = 40

    /** 分类过多会让系统日历列表很乱, 超出的归入默认日历。 */
    const val MAX_BUCKETS = 12

    /** 直接用 ARGB 常量, 避免依赖 android.graphics.Color（JVM 单测不可用）。 */
    private val PALETTE = intArrayOf(
        0xFF0078D4.toInt(),  // 蓝, 与旧日历颜色一致
        0xFF10893E.toInt(),  // 绿
        0xFFCA5010.toInt(),  // 橙
        0xFF881798.toInt(),  // 紫
        0xFFC50F1F.toInt(),  // 红
        0xFF00787F.toInt(),  // 青
        0xFF986900.toInt(),  // 棕
        0xFF4B4B4B.toInt(),  // 灰
    )

    /**
     * 允许单独建日历的分类：按名称排序后取前 [MAX_BUCKETS] 个，保证同一批事件每次结果一致。
     * 排序而不是按出现顺序, 避免事件顺序变化导致日历来回搬家。
     */
    fun allowedCategories(events: List<OutlookEvent>, splitByCategory: Boolean): List<String> {
        if (!splitByCategory) return emptyList()
        return events.asSequence()
            .mapNotNull { it.categories.firstOrNull()?.trim()?.takeIf(String::isNotEmpty) }
            .distinct()
            .sorted()
            .take(MAX_BUCKETS)
            .toList()
    }

    /** 该事件应写入哪个日历。多个分类时取第一个, 保证结果稳定。 */
    fun bucketOf(e: OutlookEvent, allowed: Collection<String>): String {
        val category = e.categories.firstOrNull()?.trim().orEmpty()
        return if (category.isNotEmpty() && category in allowed) category else DEFAULT
    }

    fun colorFor(bucket: String): Int =
        if (bucket.isEmpty()) PALETTE[0] else PALETTE[Math.floorMod(fnv1a(bucket).hashCode(), PALETTE.size)]

    /** 稳定、短、只含十六进制字符, 避免分类里的任意字符进入 NAME。 */
    private fun fnv1a(s: String): String {
        var h = 0x811c9dc5.toInt()
        for (b in s.toByteArray(Charsets.UTF_8)) {
            h = h xor b.toInt()
            h *= 0x01000193
        }
        return Integer.toHexString(h)
    }
}
