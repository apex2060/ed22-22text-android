package org.ed22.text22.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UnreadReportTest {
    @Test fun emptyIsZero() {
        val u = UnreadReport.of(emptyList())
        assertEquals(0, u.count)
        assertNull(u.latestAddress)
    }

    @Test fun countsAndPicksLatestSender() {
        val u = UnreadReport.of(listOf(
            UnreadReport.Item(100, "Mom"),
            UnreadReport.Item(300, "Dad"),
            UnreadReport.Item(200, "Ada"),
        ))
        assertEquals(3, u.count)
        assertEquals("Dad", u.latestAddress)
    }

    @Test fun blankAddressIsDropped() {
        val u = UnreadReport.of(listOf(UnreadReport.Item(1, "  "), UnreadReport.Item(2, null)))
        assertEquals(2, u.count)
        assertNull(u.latestAddress)
    }

    @Test fun neverCarriesABody() {
        // The report only has count + address; a body is not a field.
        val fields = UnreadReport.Unread::class.java.declaredFields.map { it.name }
        assertEquals(setOf("count", "latestAddress"), fields.toSet())
    }
}
