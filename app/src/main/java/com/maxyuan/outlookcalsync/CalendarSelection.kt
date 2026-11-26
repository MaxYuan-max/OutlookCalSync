package com.maxyuan.outlookcalsync

/**
 * 决定哪些 Outlook 日历参与同步。纯逻辑, 单测覆盖。
 * 规则: 首次同步时默认勾选"属于你自己的"日历; 之后新建的自己日历自动勾选; 别人共享的不自动勾选。
 * 用户手动取消勾选会被记住, 不会被任何更新覆盖。
 */
object CalendarSelection {

    data class Result(
        val selected: List<OutlookCalendar>,
        val selectedIds: Set<String>,
        val knownIds: Set<String>,
    )

    private fun ownerOfDefault(calendars: List<OutlookCalendar>): String? =
        calendars.firstOrNull { it.isDefault }?.ownerAddress?.takeIf { it.isNotEmpty() }

    /** 与默认日历同一个所有者视为"你自己的"日历。取不到默认所有者时保守地返回全部。 */
    fun ownCalendars(calendars: List<OutlookCalendar>): List<OutlookCalendar> {
        val owner = ownerOfDefault(calendars) ?: return calendars
        return calendars.filter { it.ownerAddress.equals(owner, ignoreCase = true) }
    }

    /**
     * [selected] 现在已保存的勾选集合; [known] 上次见过的日历 id 集合。
     * 两个都为空表示从未初始化: 直接选全部自己的日历。
     * 否则对"新出现的自己日历"自动补勾; 不存在的日历从结果中剔除。
     */
    fun resolve(
        calendars: List<OutlookCalendar>,
        selected: Set<String>,
        known: Set<String>,
    ): Result {
        val ids = calendars.mapTo(HashSet()) { it.id }
        if (known.isEmpty() && selected.isEmpty()) {
            val own = ownCalendars(calendars)
            return Result(own, own.mapTo(HashSet()) { it.id }, ids)
        }
        val owner = ownerOfDefault(calendars)
        val newOwned = calendars
            .filter { it.id !in known && (owner == null || it.ownerAddress.equals(owner, ignoreCase = true)) }
            .map { it.id }
        // 别人共享、你又没有勾选过的, 不自动加进来
        val merged = (selected + newOwned).intersect(ids)
        return Result(calendars.filter { it.id in merged }, merged, ids)
    }
}
