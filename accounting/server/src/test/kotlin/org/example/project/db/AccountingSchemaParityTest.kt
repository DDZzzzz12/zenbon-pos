package org.example.project.db

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import org.example.project.accounting.db.AccountingDatabase
import org.example.project.accounting.db.AccountingDecimalScales
import org.example.project.accounting.db.AccountingSqliteStubs
import org.example.project.database.PostgresBaseline
import org.example.project.db.testing.EmbeddedPostgresServer
import org.example.project.db.testing.SchemaParity
import org.example.project.db.testing.SchemaSnapshot
import org.example.project.db.testing.SqliteTestFile
import java.sql.SQLException
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Proves the three accounting schemas agree: the SQLite schema the code is generated from
 * (`:accounting-sqldelight`), the Postgres check schema (`:accounting-pgcheck`) and the schema a fresh
 * install actually creates (the fresh-install baseline, `db/baseline/postgres-baseline.sql`, read for the 27
 * accounting tables and the stubs).
 *
 * The parity tool compares families, nullability, defaults and unique sets. What it does not see is
 * checked here directly: varchar lengths, decimal precision and scale (`information_schema.columns`) and
 * the predicate of the partial unique index `sales_invoice_one_live_per_bill` (`pg_indexes`, plus a
 * behaviour test on SQLite).
 *
 * Manual step, not automated: a deliberately invalid Postgres query must fail the check module. Break a
 * query in a `.sq` file under `accounting/sqldelight/sql/queries/` (e.g. use a column that does not exist),
 * run `./gradlew :accounting-pgcheck:generateMainAccountingDatabaseInterface` and expect it to fail;
 * `:accounting-sqldelight:jvmTest` depends on that task, so the tests fail too.
 */
class AccountingSchemaParityTest {
    /** A copy of the fresh-install baseline (`db/baseline/postgres-baseline.sql`), the whole installation's schema. */
    private fun productionSchema(): DataSource = EmbeddedPostgresServer.newDatabaseFromTemplate("baseline", PostgresBaseline::apply)

    private fun checkSchemaDatabase(): DataSource {
        val dataSource = EmbeddedPostgresServer.newDatabase()
        AccountingPgSchema.create(dataSource)
        return dataSource
    }

    @Test
    fun `production schema matches the Postgres check schema`() {
        val production = SchemaSnapshot.ofPostgres(productionSchema()).associateBy { it.name }
        val check = SchemaSnapshot.ofPostgres(checkSchemaDatabase())
        val diffs = mutableListOf<String>()
        for (table in check) {
            val prod = production[table.name]
            if (prod == null) {
                diffs += "table ${table.name}: missing in production"
                continue
            }
            val prodCols = prod.columns.associateBy { it.name }
            for (col in table.columns) {
                val other = prodCols[col.name]
                if (other == null) {
                    diffs += "${table.name}.${col.name}: missing in production"
                    continue
                }
                if (col.family != other.family) diffs += "${table.name}.${col.name}: family check=${col.family} production=${other.family}"
                if (col.nullable != other.nullable) diffs += "${table.name}.${col.name}: nullable check=${col.nullable} production=${other.nullable}"
                if (col.default != other.default) diffs += "${table.name}.${col.name}: default check=${col.default} production=${other.default}"
            }
            if (table.name !in STUB_TABLES) {
                val checkNames = table.columns.map { it.name }.toSet()
                prod.columns.filter { it.name !in checkNames }.forEach { diffs += "${table.name}.${it.name}: missing in check schema" }
                if (table.uniqueColumnSets != prod.uniqueColumnSets) {
                    diffs += "${table.name}: unique sets check=${table.uniqueColumnSets} production=${prod.uniqueColumnSets}"
                }
            }
        }
        val checkNames = check.map { it.name }.toSet()
        ACCOUNTING_TABLES.filter { it !in checkNames }.forEach { diffs += "table $it: missing in check schema" }
        assertEquals(emptyList<String>(), diffs)
    }

    @Test
    fun `every listed accounting table is a table of the fresh-install baseline`() {
        assertEquals(27, OWNED_TABLES.toSet().size, "the owned-table list has a duplicate or lost a table")
        val baseline = baselineTables()
        assertTrue(baseline.size >= 110, "the baseline snapshot lists only ${baseline.size} tables")
        assertEquals(emptyList<String>(), ACCOUNTING_TABLES.filter { it !in baseline }, "listed tables missing in the baseline")
    }

    @Test
    fun `SQLite schema matches the production schema`() {
        SqliteTestFile().use { file ->
            val driver = JdbcSqliteDriver("jdbc:sqlite:${file.path}")
            try {
                AccountingDatabase.Schema.create(driver)
                val sqlite = SchemaSnapshot.ofSqlite(driver)
                val sqliteNames = sqlite.map { it.name }.toSet()
                assertEquals(emptyList<String>(), ACCOUNTING_TABLES.filter { it !in sqliteNames }, "tables missing in the SQLite schema")
                SchemaParity.assertMatches(
                    sqlite = sqlite,
                    postgres = SchemaSnapshot.ofPostgres(productionSchema()),
                    sqliteFamilies = SQLITE_FAMILIES,
                    stubTables = STUB_TABLES,
                )
            } finally {
                driver.close()
            }
        }
    }

    @Test
    fun `Postgres check schema carries production's lengths, precision and scale`() {
        val owned = ACCOUNTING_TABLES.filter { it !in STUB_TABLES }.toSet()
        val production = columnSizes(productionSchema()).filterKeys { it.substringBefore('.') in owned }
        val check = columnSizes(checkSchemaDatabase()).filterKeys { it.substringBefore('.') in owned }
        assertEquals(
            owned.size,
            production.keys
                .map { it.substringBefore('.') }
                .toSet()
                .size,
            "production lacks an accounting table",
        )
        assertEquals(production.toSortedMap(), check.toSortedMap())
    }

    @Test
    fun `the live-invoice-per-bill index has the same predicate in production and the check schema`() {
        val production = indexDefinition(productionSchema(), LIVE_INVOICE_PER_BILL)
        val check = indexDefinition(checkSchemaDatabase(), LIVE_INVOICE_PER_BILL)
        assertNotNull(production, "production has no $LIVE_INVOICE_PER_BILL")
        assertEquals(production, check)
    }

    @Test
    fun `on SQLite a bill has at most one live sales invoice`() {
        SqliteTestFile().use { file ->
            val driver = JdbcSqliteDriver("jdbc:sqlite:${file.path}")
            try {
                AccountingDatabase.Schema.create(driver)
                driver.execute(null, "INSERT INTO shop_info (shop_id) VALUES (1)", 0)
                driver.execute(null, "INSERT INTO bill (id) VALUES (7)", 0)
                driver.execute(null, salesInvoice(billId = "7", status = "CANCELLED"), 0)
                driver.execute(null, salesInvoice(billId = "7", status = "CANCELLED"), 0)
                driver.execute(null, salesInvoice(billId = "7", status = "ISSUED"), 0)
                assertFailsWith<SQLException> { driver.execute(null, salesInvoice(billId = "7", status = "ISSUED"), 0) }
                // invoice_number is nullable and unique: drafts without a number do not collide.
                driver.execute(null, salesInvoice(billId = "NULL", status = "DRAFT"), 0)
                driver.execute(null, salesInvoice(billId = "NULL", status = "DRAFT"), 0)
            } finally {
                driver.close()
            }
        }
    }

    /** `table.column` → (character_maximum_length, numeric_precision, numeric_scale) of the public schema. */
    private fun columnSizes(dataSource: DataSource): Map<String, List<Int?>> =
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement
                    .executeQuery(
                        "SELECT table_name, column_name, character_maximum_length, numeric_precision, numeric_scale " +
                            "FROM information_schema.columns WHERE table_schema = 'public'",
                    ).use { rs ->
                        buildMap {
                            while (rs.next()) {
                                val sizes = (3..5).map { i -> rs.getInt(i).takeUnless { rs.wasNull() } }
                                put("${rs.getString(1)}.${rs.getString(2)}", sizes)
                            }
                        }
                    }
            }
        }

    private fun indexDefinition(
        dataSource: DataSource,
        indexName: String,
    ): String? =
        dataSource.connection.use { connection ->
            connection.prepareStatement("SELECT indexdef FROM pg_indexes WHERE indexname = ?").use { statement ->
                statement.setString(1, indexName)
                statement.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
            }
        }

    private fun salesInvoice(
        billId: String,
        status: String,
    ): String =
        "INSERT INTO sales_invoice (shop_id, revenue_origin, buyer_name, issue_date, service_date, created_at, bill_id, status) " +
            "VALUES (1, 'POS_SETTLED', 'Guest', '$TIMESTAMP', '$TIMESTAMP', '$TIMESTAMP', $billId, '$status')"

    private companion object {
        const val LIVE_INVOICE_PER_BILL = "sales_invoice_one_live_per_bill"

        /** A timestamp as LocalDateTimeTextAdapter writes it. */
        const val TIMESTAMP = "2026-11-08T10:00:00.000000"

        /** Stubs carry only the key column the accounting tables reference; production has many more. */
        val STUB_TABLES: Set<String> = AccountingSqliteStubs.TABLES

        /** The 27 tables the accounting area owns, by SQL name. */
        val OWNED_TABLES: List<String> =
            listOf(
                "business_partner",
                "supplier",
                "supplier_bank_account",
                "bank_account",
                "documents",
                "document_links",
                "document_invoice_metadata",
                "document_bank_statement_metadata",
                "contract",
                "invoice",
                "invoice_line",
                "invoice_vat_breakdown",
                "invoice_allowance_charge",
                "invoice_booking",
                "contract_instalment",
                "bank_statement",
                "bank_statement_transaction",
                "datev_export_log",
                "issue_report_settings",
                "debtor",
                "sales_invoice",
                "sales_invoice_line",
                "sales_invoice_vat_breakdown",
                "sales_invoice_allowance_charge",
                "sales_invoice_booking",
                "ar_number_sequence",
                "payment_allocation",
            )

        val ACCOUNTING_TABLES: List<String> = OWNED_TABLES + STUB_TABLES

        /** The table names of the fresh-install baseline snapshot (`db/baseline/postgres-baseline.schema.txt`), no database started. */
        fun baselineTables(): Set<String> {
            val snapshot =
                requireNotNull(AccountingSchemaParityTest::class.java.classLoader.getResource(BASELINE_SNAPSHOT)) {
                    "$BASELINE_SNAPSHOT is not on the test classpath"
                }.readText()
            return snapshot
                .lineSequence()
                .filter { it.startsWith("column ") }
                .map { it.removePrefix("column ").substringBefore('.') }
                .toSet()
        }

        const val BASELINE_SNAPSHOT = "db/baseline/postgres-baseline.schema.txt"

        /** Every SQLite column whose logical type is not its declared storage type. */
        val SQLITE_FAMILIES: Map<String, String> =
            buildMap {
                AccountingDecimalScales.ALL.keys.forEach { put(it, "decimal") }

                fun timestamps(
                    table: String,
                    vararg columns: String,
                ) = columns.forEach { put("$table.$it", "timestamp") }
                timestamps("bank_account", "created_at", "updated_at")
                timestamps("contract_instalment", "due_date", "created_at")
                timestamps("contract", "start_date", "end_date", "created_at", "updated_at")
                timestamps("datev_export_log", "period_start", "period_end", "exported_at")
                timestamps("debtor", "created_at", "updated_at")
                timestamps("bank_statement", "statement_date", "period_start", "period_end", "created_at", "updated_at")
                timestamps("bank_statement_transaction", "booking_date", "value_date", "reversal_processed_at")
                timestamps("document_bank_statement_metadata", "statement_date", "period_start", "period_end")
                timestamps(
                    "document_invoice_metadata",
                    "invoice_date",
                    "due_date",
                    "delivery_date",
                    "paid_at",
                    "delivery_date_start",
                    "delivery_date_end",
                )
                timestamps("document_links", "linked_at")
                timestamps("documents", "uploaded_at", "updated_at")
                timestamps("invoice_booking", "paid_at")
                timestamps("invoice", "issue_date", "due_date", "delivery_date", "created_at", "updated_at", "reviewed_at")
                timestamps("business_partner", "created_at", "updated_at")
                timestamps("sales_invoice_booking", "posted_at")
                timestamps(
                    "sales_invoice",
                    "issue_date",
                    "service_date",
                    "due_date",
                    "tse_start_time",
                    "tse_end_time",
                    "issued_at",
                    "cancelled_at",
                    "created_at",
                    "updated_at",
                )
                timestamps("supplier", "created_at", "updated_at")
                timestamps("payment_allocation", "created_at")

                listOf("token_set_at", "updated_at").forEach { put("issue_report_settings.$it", "timestamptz") }

                listOf(
                    "datev_export_log.exported_by_user_id",
                    "debtor.customer_id",
                    "documents.uploaded_by",
                    "sales_invoice.issued_by",
                    "sales_invoice.cancelled_by",
                    "employees.employee_id",
                    "customers.customer_id",
                ).forEach { put(it, "uuid") }

                listOf(
                    "bank_account.is_active",
                    "contract.expects_invoice",
                    "contract.is_active",
                    "debtor.is_active",
                    "bank_statement_transaction.reversal_indicator",
                    "document_invoice_metadata.payment_dunning_block",
                    "documents.is_active",
                    "invoice_allowance_charge.is_charge",
                    "invoice_booking.payment_dunning_block",
                    "issue_report_settings.is_public",
                    "issue_report_settings.use_update_token",
                    "business_partner.is_active",
                    "sales_invoice_allowance_charge.is_charge",
                    "supplier_bank_account.verified",
                    "supplier.is_provisional",
                    "supplier.is_active",
                ).forEach { put(it, "boolean") }
            }
    }
}
