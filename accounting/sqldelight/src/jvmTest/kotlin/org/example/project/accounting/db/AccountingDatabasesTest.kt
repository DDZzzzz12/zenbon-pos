package org.example.project.accounting.db

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class AccountingDatabasesTest {
    @Test
    fun `the schema creates on SQLite and payment_allocation references its seven sources and targets`() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            AccountingDatabase.Schema.create(driver)
            AccountingDatabases.create(driver)
            val referenced =
                driver
                    .executeQuery(
                        identifier = null,
                        sql = "PRAGMA foreign_key_list(payment_allocation)",
                        mapper = { cursor ->
                            val tables = mutableSetOf<String>()
                            // Column 2 of foreign_key_list is the referenced table.
                            while (cursor.next().value) tables += requireNotNull(cursor.getString(2))
                            QueryResult.Value(tables)
                        },
                        parameters = 0,
                    ).value
            assertEquals(
                setOf(
                    "kassenbuch_header",
                    "bill",
                    "bank_statement_transaction",
                    "invoice",
                    "sales_invoice",
                    "contract_instalment",
                    "bank_account",
                ),
                referenced,
            )
        } finally {
            driver.close()
        }
    }

    @Test
    fun `decimal scales are looked up by table and column`() {
        assertEquals(4, AccountingDecimalScales.scaleOf("invoice", "open_amount"))
        assertEquals(6, AccountingDecimalScales.scaleOf("document_invoice_metadata", "exchange_rate"))
    }

    @Test
    fun `an unknown decimal column is refused`() {
        assertFailsWith<IllegalArgumentException> { AccountingDecimalScales.scaleOf("invoice", "no_such_column") }
    }
}
