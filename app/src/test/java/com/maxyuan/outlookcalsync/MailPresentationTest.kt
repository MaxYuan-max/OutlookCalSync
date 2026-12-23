package com.maxyuan.outlookcalsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

class MailPresentationTest {
    @Test fun dateHeadingsUseLocalMidnightEvenAcrossNewYear() {
        val local = ZoneOffset.ofHours(8)
        val today = LocalDate.of(2026, 1, 1)
        val midnight = Instant.parse("2025-12-31T16:00:00Z").toEpochMilli()
        assertEquals("今天", MailPresentation.dateLabel(midnight, today, local))
        assertEquals("00:00", MailPresentation.time(midnight, local))
        assertEquals("昨天", MailPresentation.dateLabel(midnight - 1, today, local))
        assertEquals("2025年12月30日", MailPresentation.dateLabel(midnight - 86_400_001, today, local))
        assertEquals("", MailPresentation.time(0, local))
    }

    @Test fun avatarHandlesEastAsianNamesEmailAndEmptySenders() {
        assertEquals("陈", MailPresentation.initials("陈思远"))
        assertEquals("AP", MailPresentation.initials(" Alice B. Park (Design) "))
        assertEquals("M", MailPresentation.initials("matt@example.com"))
        assertEquals("?", MailPresentation.initials("   "))
        assertEquals("𠮷", MailPresentation.initials("𠮷野"))
        // This String hashes to Int.MIN_VALUE: abs(hash) would produce a negative palette index.
        val name = "polygenelubricants"
        assertEquals(Int.MIN_VALUE, name.hashCode())
        assertNotEquals(MailPresentation.avatarColors(name, false), MailPresentation.avatarColors(name, true))
    }
}
