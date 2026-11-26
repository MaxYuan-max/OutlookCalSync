package com.maxyuan.outlookcalsync

import org.junit.Assert.assertEquals
import org.junit.Test

class BucketsTest {
    private fun ev(vararg categories: String) = OutlookEvent(
        id = "id", iCalUId = "uid", subject = "s", startMillis = 0, endMillis = 1,
        isAllDay = false, location = "", description = "", reminderMinutes = null,
        showAs = "busy", response = "accepted", lastModified = "", changeKey = "",
        categories = categories.toList(),
    )

    @Test fun splittingOffHasNoCategoriesAndEverythingGoesToDefault() {
        assertEquals(emptyList<String>(), Buckets.allowedCategories(listOf(ev("工作")), splitByCategory = false))
        assertEquals(Buckets.DEFAULT, Buckets.bucketOf(ev("工作"), emptyList()))
    }

    @Test fun splittingOnUsesFirstCategory() {
        val allowed = Buckets.allowedCategories(listOf(ev("工作", "重要")), splitByCategory = true)
        assertEquals(listOf("工作"), allowed)
        assertEquals("工作", Buckets.bucketOf(ev("工作", "重要"), allowed))
    }

    @Test fun uncategorizedGoesToDefault() {
        val allowed = Buckets.allowedCategories(listOf(ev()), splitByCategory = true)
        assertEquals(emptyList<String>(), allowed)
        assertEquals(Buckets.DEFAULT, Buckets.bucketOf(ev(), allowed))
        assertEquals(Buckets.DEFAULT, Buckets.bucketOf(ev("   "), allowed))
    }

    @Test fun categoryIsTrimmed() {
        val allowed = Buckets.allowedCategories(listOf(ev(" 工作 ")), splitByCategory = true)
        assertEquals(listOf("工作"), allowed)
        assertEquals("工作", Buckets.bucketOf(ev(" 工作 "), allowed))
    }

    @Test fun tooManyCategoriesOverflowToDefault() {
        val events = (1..Buckets.MAX_BUCKETS + 5).map { ev("c%02d".format(it)) }
        val allowed = Buckets.allowedCategories(events, splitByCategory = true)
        assertEquals(Buckets.MAX_BUCKETS, allowed.size)
        assertEquals("c01", Buckets.bucketOf(ev("c01"), allowed))
        // 排序后最大的几个被排除, 落到默认日历
        assertEquals(Buckets.DEFAULT, Buckets.bucketOf(ev("c%02d".format(Buckets.MAX_BUCKETS + 5)), allowed))
    }

    // 结果只取决于事件集合, 与输入顺序无关, 否则日历会来回搬。
    @Test fun allowedCategoriesDoNotDependOnInputOrder() {
        val a = Buckets.allowedCategories(listOf(ev("乙"), ev("甲"), ev("丙")), splitByCategory = true)
        val b = Buckets.allowedCategories(listOf(ev("丙"), ev("甲"), ev("乙")), splitByCategory = true)
        assertEquals(a, b)
        assertEquals(listOf("丙", "乙", "甲"), a)
    }

    @Test fun emptyCategoryNamesAreIgnored() {
        val allowed = Buckets.allowedCategories(listOf(ev(""), ev(" "), ev("工作")), splitByCategory = true)
        assertEquals(listOf("工作"), allowed)
    }

    @Test fun colorIsDeterministicAndDefaultMatchesLegacyBlue() {
        assertEquals(0xFF0078D4.toInt(), Buckets.colorFor(Buckets.DEFAULT))
        assertEquals(Buckets.colorFor("工作"), Buckets.colorFor("工作"))
    }
}
