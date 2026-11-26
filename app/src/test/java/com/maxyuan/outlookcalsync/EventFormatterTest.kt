package com.maxyuan.outlookcalsync

import org.junit.Assert.assertEquals
import org.junit.Test

class EventFormatterTest {
    @Test fun peopleWatchStripsTrailingPeopleAndKeepsOnlyOrganizerAttendeesAndTentative() {
        val body = """
            会议主题：Weekly Management Sync

            会议室 / 地点：Room 101; Microsoft Teams Meeting

            组织者 / 预订人：Alice Lin

            已确认与会者：

              *   bobc (Bob Chen) — 本人公开日历已确认
              *   alicel (Alice Lin) — 本人公开日历已确认

            可能与会者：

              *   carolw (Carol Wu) — 同时间段忙碌（匹配公开日历事件）
              *   davep (Dave Park) — 同时间段忙碌（匹配公开日历事件）；该时段共 3 个候选事件

            pw-id:00000000000000000000:111111111111
        """.trimIndent()

        val formatted = EventFormatter.format(
            rawSubject = "Weekly Management Sync [bobc, alicel | ?carolw, davep]",
            organizerName = "Owner Name",
            joinUrl = "",
            bodyContent = body,
            bodyIsHtml = false,
            isDefaultCalendar = false,
        )

        assertEquals("Weekly Management Sync", formatted.subject)
        assertEquals(
            """
            Organizer: Alice Lin

            Attendees:
            - Bob Chen
            - Alice Lin

            Tentative:
            - Carol Wu
            - Dave Park
            """.trimIndent(),
            formatted.description,
        )
    }

    @Test fun fallsBackToCalendarSourceWhenOrganizerLineAbsent() {
        val body = """
            会议主题：Project Sync

            会议室 / 地点：Microsoft Teams Meeting

            日历来源：Bob Chen, Alice Lin

            已确认与会者：
              *   bobc (Bob Chen) — 本人公开日历已确认
        """.trimIndent()

        val formatted = EventFormatter.format(
            rawSubject = "Project Sync [bobc, alicel]",
            organizerName = "Owner Name",
            joinUrl = "",
            bodyContent = body,
            bodyIsHtml = false,
            isDefaultCalendar = false,
        )

        assertEquals("Project Sync", formatted.subject)
        assertEquals(
            """
            Organizer: Bob Chen, Alice Lin

            Attendees:
            - Bob Chen
            """.trimIndent(),
            formatted.description,
        )
    }

    @Test fun unknownMeetingWithOnlyMaybeAttendeesOmitsEmptySections() {
        val body = """
            会议主题：未知（无匹配的公开日历事件）

            会议室 / 地点：无会议室预订

            可能与会者：

              *   eves (Eve Sun (Team-Mobile 3)) — 非空闲日程

            pw-id:22222222222222222222:333333333333
        """.trimIndent()

        val formatted = EventFormatter.format(
            rawSubject = "未知会议 [?eves]",
            organizerName = "Owner Name",
            joinUrl = "",
            bodyContent = body,
            bodyIsHtml = false,
            isDefaultCalendar = false,
        )

        assertEquals("未知会议", formatted.subject)
        assertEquals(
            """
            Tentative:
            - Eve Sun
            """.trimIndent(),
            formatted.description,
        )
    }

    @Test fun primaryCalendarKeepsOriginalSubjectAndShortDescription() {
        val formatted = EventFormatter.format(
            rawSubject = "Weekly Sync [Team]",
            organizerName = "Carol Wu",
            joinUrl = "https://teams.microsoft.com/l/meetup-join/example",
            bodyContent = "Long Teams boilerplate...",
            bodyIsHtml = false,
            isDefaultCalendar = true,
        )

        assertEquals("Weekly Sync [Team]", formatted.subject)
        assertEquals("Organizer: Carol Wu\nJoin: https://teams.microsoft.com/l/meetup-join/example", formatted.description)
    }

    @Test fun htmlBodyFallbackParsesStructuredSections() {
        val html = "<p><b>组织者 / 预订人：</b>Alice Lin</p><p><b>已确认与会者：</b></p><ul><li>bobc (Bob Chen)</li></ul>"
        val formatted = EventFormatter.format(
            rawSubject = "Design Review [bobc]",
            organizerName = "Owner Name",
            joinUrl = "",
            bodyContent = html,
            bodyIsHtml = true,
            isDefaultCalendar = false,
        )

        assertEquals("Design Review", formatted.subject)
        assertEquals("Organizer: Alice Lin\n\nAttendees:\n- Bob Chen", formatted.description)
    }
}
