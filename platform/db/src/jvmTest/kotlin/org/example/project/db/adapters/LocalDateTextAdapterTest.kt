package org.example.project.db.adapters

import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class LocalDateTextAdapterTest {
    @Test
    fun roundTripsIsoDate() {
        val date = LocalDate(2026, 2, 28)
        assertEquals("2026-02-28", LocalDateTextAdapter.encode(date))
        assertEquals(date, LocalDateTextAdapter.decode("2026-02-28"))
    }

    @Test
    fun decodeRejectsUnpaddedDate() {
        assertFailsWith<IllegalArgumentException> { LocalDateTextAdapter.decode("2026-2-28") }
    }
}
