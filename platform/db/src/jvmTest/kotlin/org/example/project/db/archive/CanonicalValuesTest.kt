package org.example.project.db.archive

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class CanonicalValuesTest {
    private fun c(
        family: ColumnFamily,
        raw: String?,
        scale: Int? = null,
    ) = CanonicalValues.canonical(family, scale, raw)

    @Test
    fun `booleans in every spelling`() {
        listOf("t", "true", "1", "TRUE").forEach { assertEquals("true", c(ColumnFamily.BOOLEAN, it)) }
        listOf("f", "false", "0").forEach { assertEquals("false", c(ColumnFamily.BOOLEAN, it)) }
        assertFailsWith<IllegalArgumentException> { c(ColumnFamily.BOOLEAN, "yes") }
    }

    @Test
    fun `timestamps take the T form with six fraction digits`() {
        assertEquals("2026-03-14T09:00:00.500000", c(ColumnFamily.TIMESTAMP, "2026-03-14 09:00:00.5"))
        assertEquals("2026-03-14T09:00:00.500000", c(ColumnFamily.TIMESTAMP, "2026-03-14T09:00:00.500000"))
        assertEquals("2026-03-14T09:00:00.000000", c(ColumnFamily.TIMESTAMP, "2026-03-14 09:00:00"))
    }

    @Test
    fun `timestamptz is the same instant in UTC with Z`() {
        assertEquals("2026-03-14T08:00:00.500000Z", c(ColumnFamily.TIMESTAMPTZ, "2026-03-14 09:00:00.5+01"))
        assertEquals("2026-03-14T08:00:00.500000Z", c(ColumnFamily.TIMESTAMPTZ, "2026-03-14T08:00:00.500000Z"))
        assertEquals("2026-03-14T08:00:00.000000Z", c(ColumnFamily.TIMESTAMPTZ, "2026-03-14 08:00:00+00"))
    }

    @Test
    fun `decimals are padded to the column scale and never rounded`() {
        assertEquals("0.3000", c(ColumnFamily.DECIMAL, "0.3", 4))
        assertEquals("-12.5000", c(ColumnFamily.DECIMAL, "-12.5", 4))
        assertFailsWith<IllegalArgumentException> { c(ColumnFamily.DECIMAL, "0.30001", 4) }
    }

    @Test
    fun `reals are plain shortest decimals`() {
        assertEquals("100", c(ColumnFamily.REAL, "100"))
        assertEquals("100", c(ColumnFamily.REAL, "100.0"))
        assertEquals("1.5", c(ColumnFamily.REAL, "1.5"))
        assertEquals("0.000015", c(ColumnFamily.REAL, "1.5E-5"))
        assertEquals("-2.25", c(ColumnFamily.REAL, "-2.25"))
        assertEquals("0", c(ColumnFamily.REAL, "-0.0"))
        assertEquals("12300000000", c(ColumnFamily.REAL, "1.23E10"))
    }

    @Test
    fun `uuid binary time date integer`() {
        assertEquals("0f8fad5b-d9cb-469f-a165-70867728950e", c(ColumnFamily.UUID, "0F8FAD5B-D9CB-469F-A165-70867728950E"))
        assertEquals("\\xdead", c(ColumnFamily.BINARY, "\\xDEAD"))
        assertFailsWith<IllegalArgumentException> { c(ColumnFamily.BINARY, "dead") }
        assertEquals("09:30:00", c(ColumnFamily.TIME, "09:30"))
        assertEquals("09:30:05", c(ColumnFamily.TIME, "09:30:05"))
        assertEquals("2026-03-14", c(ColumnFamily.DATE, "2026-03-14"))
        assertEquals("42", c(ColumnFamily.INTEGER, "42"))
    }

    @Test
    fun `NULL stays NULL and the empty string stays empty`() {
        assertNull(c(ColumnFamily.TEXT, null))
        assertNull(c(ColumnFamily.DECIMAL, null, 4))
        assertEquals("", c(ColumnFamily.TEXT, ""))
        assertEquals(" a ", c(ColumnFamily.TEXT, " a "))
    }
}
