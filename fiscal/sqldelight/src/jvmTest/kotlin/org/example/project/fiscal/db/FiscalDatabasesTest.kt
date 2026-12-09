package org.example.project.fiscal.db

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class FiscalDatabasesTest {
    @Test
    fun `the schema creates on SQLite and kassenbuch_header references its seven tables`() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            FiscalDatabase.Schema.create(driver)
            FiscalDatabases.create(driver)
            val referenced =
                driver
                    .executeQuery(
                        identifier = null,
                        sql = "PRAGMA foreign_key_list(kassenbuch_header)",
                        mapper = { cursor ->
                            val tables = mutableSetOf<String>()
                            // Column 2 of foreign_key_list is the referenced table.
                            while (cursor.next().value) tables += requireNotNull(cursor.getString(2))
                            QueryResult.Value(tables)
                        },
                        parameters = 0,
                    ).value
            assertEquals(
                setOf("shop_info", "cash_book", "employees", "tse_transaction", "zbon", "kassenbuch_header", "documents"),
                referenced,
            )
        } finally {
            driver.close()
        }
    }

    @Test
    fun `decimal scales are looked up by table and column`() {
        assertEquals(2, FiscalDecimalScales.scaleOf("kassenbuch_line_item", "vorz_betrag"))
        assertEquals(4, FiscalDecimalScales.scaleOf("zbon", "closing_balance"))
    }

    @Test
    fun `an unknown decimal column is refused`() {
        assertFailsWith<IllegalArgumentException> { FiscalDecimalScales.scaleOf("zbon", "no_such_column") }
    }
}
