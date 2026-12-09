package org.example.project.ecr.db

import kotlinx.datetime.LocalTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LocalTimeTextAdapterTest {
    @Test
    fun `encodes fixed width with six fraction digits`() {
        assertEquals("08:00:00.000000", LocalTimeTextAdapter.encode(LocalTime(8, 0)))
        assertEquals("23:59:59.123456", LocalTimeTextAdapter.encode(LocalTime(23, 59, 59, 123_456_789)))
    }

    @Test
    fun `decodes with no fraction, a short fraction and a long one`() {
        assertEquals(LocalTime(8, 0), LocalTimeTextAdapter.decode("08:00:00"))
        assertEquals(LocalTime(8, 0, 0, 500_000_000), LocalTimeTextAdapter.decode("08:00:00.5"))
        assertEquals(LocalTime(8, 0, 0, 123_456_000), LocalTimeTextAdapter.decode("08:00:00.123456789"))
    }

    @Test
    fun `round trips to the microsecond`() {
        val time = LocalTime(8, 0, 30, 1_000)
        assertEquals(time, LocalTimeTextAdapter.decode(LocalTimeTextAdapter.encode(time)))
    }

    @Test
    fun `text order is time order`() {
        val later = LocalTimeTextAdapter.encode(LocalTime(9, 30, 15))
        val earlier = LocalTimeTextAdapter.encode(LocalTime(9, 30, 0, 900_000_000))
        assertEquals("09:30:00.900000", earlier)
        assertTrue(later > earlier, "$later must sort after $earlier")
    }
}
