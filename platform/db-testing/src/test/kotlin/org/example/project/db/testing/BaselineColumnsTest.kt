package org.example.project.db.testing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class BaselineColumnsTest {
    @Test
    fun `tables are read from the baseline snapshot`() {
        val tables = BaselineColumns.tables()
        assertTrue(tables.containsAll(setOf("bill", "sales_invoice", "employees")), "missing core tables: $tables")
        assertTrue(tables.size >= 110, "only ${tables.size} tables: is the snapshot truncated?")
    }

    @Test
    fun `columns of a table are its snapshot columns`() {
        assertTrue("password_hash" in BaselineColumns.columnsOf("employees"))
    }

    @Test
    fun `numeric scales are the snapshot's digits`() {
        val scales = BaselineColumns.numericScales()
        assertEquals(4, scales["bank_statement.closing_balance"])
        assertEquals(null, scales["invoice.extraction_source"], "a varchar column is not numeric")
    }

    @Test
    fun `an unknown table fails naming the table`() {
        val error = assertFailsWith<IllegalArgumentException> { BaselineColumns.columnsOf("nope") }
        assertTrue("nope" in error.message.orEmpty(), error.message)
    }
}
