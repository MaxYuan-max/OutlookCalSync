package com.maxyuan.outlookcalsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class GraphCalendarListTest {
    private val listUrl = "https://graph.microsoft.com/v1.0/me/calendars"

    @Test fun usesStandardEndpointAndReadsCalendarName() {
        val calendars = listOutlookCalendars { url ->
            assertEquals(listUrl, url)
            HttpResult(200, """
                {"value":[
                    {"id":"default","name":"Calendar","isDefaultCalendar":true,"canEdit":true,
                     "owner":{"address":"me@example.invalid"}},
                    {"id":"shared","name":"Shared calendar","canEdit":false,
                     "owner":{"address":"other@example.invalid"}}
                ]}
            """.trimIndent(), "")
        }

        assertEquals(listOf("Calendar", "Shared calendar"), calendars.map { it.displayName })
        assertEquals("me@example.invalid", calendars[0].ownerAddress)
        assertTrue(calendars[0].isDefault)
        assertFalse(calendars[1].canEdit)
    }

    @Test fun followsServerPaginationLink() {
        val next = "$listUrl?\$skip=1"
        val requested = mutableListOf<String>()
        val calendars = listOutlookCalendars { url ->
            requested += url
            when (url) {
                listUrl -> HttpResult(200, """{"value":[{"id":"one","name":"Calendar"}],"@odata.nextLink":"$next"}""", "")
                next -> HttpResult(200, """{"value":[{"id":"two","name":"Second calendar"}],"@odata.nextLink":null}""", "")
                else -> error("Unexpected page: $url")
            }
        }

        assertEquals(listOf(listUrl, next), requested)
        assertEquals(listOf("one", "two"), calendars.map { it.id })
        assertEquals("Second calendar", calendars[1].displayName)
    }

    @Test fun reportsHttpFailureWithoutRetainingRawResponse() {
        val failure = assertThrows(GraphException::class.java) {
            listOutlookCalendars {
                HttpResult(403, """{"error":{"code":"ErrorAccessDenied","message":"private details"}}""", "id-123")
            }
        }

        assertTrue(failure.needsUser)
        assertEquals(403, failure.statusCode)
        assertEquals("列出日历失败 (HTTP 403): ErrorAccessDenied | request-id=id-123", failure.message)
    }

    @Test fun nullJsonFieldsAreTreatedAsEmpty() {
        val calendars = listOutlookCalendars {
            HttpResult(200, """{"value":[{"id":"c1","name":null,"owner":{"address":null}}]}""", "")
        }
        assertEquals("(未命名日历)", calendars.single().displayName)
        assertEquals("", calendars.single().ownerAddress)
    }
}
