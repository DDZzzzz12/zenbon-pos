package org.example.project.db

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import org.example.project.database.PostgresBaseline
import org.example.project.db.testing.EmbeddedPostgresServer
import org.example.project.db.testing.SchemaParity
import org.example.project.db.testing.SchemaSnapshot
import org.example.project.db.testing.ScratchDdl
import org.example.project.db.testing.SqliteTestFile
import org.example.project.ecr.db.EcrDatabase
import org.example.project.ecr.db.EcrSqliteStubs
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Proves the three ecr schemas agree: the SQLite schema the code is generated from (`:ecr-sqldelight`), the
 * Postgres check schema (`:ecr-pgcheck`) and the schema a fresh install actually creates (the fresh-install
 * baseline, `db/baseline/postgres-baseline.sql`, read for the 45 ecr tables and the stubs) — columns, families,
 * nullability, defaults, unique sets and primary keys. Foreign keys are not compared.
 *
 * Manual step, not automated: a deliberately invalid Postgres query must fail the check module. Break a
 * query in a `.sq` file under `ecr/sqldelight/sql/queries/` (e.g. use a column that does not exist), run
 * `./gradlew :ecr-pgcheck:generateMainEcrDatabaseInterface` and expect it to fail; `:ecr-sqldelight:jvmTest`
 * depends on that task, so the tests fail too.
 */
class EcrSchemaParityTest {
    private val checkSchema = EcrTestEngines.pgSchema()

    /** A copy of the fresh-install baseline (`db/baseline/postgres-baseline.sql`), the whole installation's schema. */
    private fun productionSchema(): DataSource = EmbeddedPostgresServer.newDatabaseFromTemplate("baseline", PostgresBaseline::apply)

    private fun checkSchemaDatabase(): DataSource {
        val dataSource = EmbeddedPostgresServer.newDatabase()
        dataSource.connection.use { it.createStatement().execute(ScratchDdl.fromSq(checkSchema)) }
        return dataSource
    }

    @Test
    fun `every listed ecr table is a table of the fresh-install baseline`() {
        assertEquals(45, OWNED_TABLES.toSet().size, "the owned-table list has a duplicate or lost a table")
        val baseline = baselineTables()
        assertTrue(baseline.size >= 110, "the baseline snapshot lists only ${baseline.size} tables")
        assertEquals(emptyList<String>(), ECR_TABLES.filter { it !in baseline }, "listed tables missing in the baseline")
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
        ECR_TABLES.filter { it !in checkNames }.forEach { diffs += "table $it: missing in check schema" }
        assertEquals(emptyList<String>(), diffs)
    }

    @Test
    fun `SQLite schema matches the production schema`() {
        withSqliteSchema { driver ->
            val sqlite = SchemaSnapshot.ofSqlite(driver)
            val sqliteNames = sqlite.map { it.name }.toSet()
            assertEquals(emptyList<String>(), ECR_TABLES.filter { it !in sqliteNames }, "tables missing in the SQLite schema")
            SchemaParity.assertMatches(
                sqlite = sqlite,
                postgres = SchemaSnapshot.ofPostgres(productionSchema()),
                sqliteFamilies = SQLITE_FAMILIES,
                stubTables = STUB_TABLES,
            )
        }
    }

    @Test
    fun `primary keys match on all three schemas`() {
        val production = postgresPrimaryKeys(productionSchema())
        val check = postgresPrimaryKeys(checkSchemaDatabase())
        val sqlite = withSqliteSchema(::sqlitePrimaryKeys)
        val diffs = mutableListOf<String>()
        for (table in ECR_TABLES - STUB_TABLES) {
            val expected = production[table]
            if (check[table] != expected) diffs += "$table: primary key check=${check[table]} production=$expected"
            if (sqlite[table] != expected) diffs += "$table: primary key sqlite=${sqlite[table]} production=$expected"
        }
        val composite = production.filterKeys { it in ECR_TABLES }.filterValues { it.size > 1 }
        if (composite != COMPOSITE_KEYS) diffs += "composite primary keys: production=$composite expected=$COMPOSITE_KEYS"
        assertEquals(emptyList<String>(), diffs)
    }

    private fun <T> withSqliteSchema(block: (SqlDriver) -> T): T =
        SqliteTestFile().use { file ->
            JdbcSqliteDriver("jdbc:sqlite:${file.path}").use { driver ->
                EcrDatabase.Schema.create(driver)
                block(driver)
            }
        }

    /** Table name to its primary-key columns (pg_index indisprimary), for every table in the public schema. */
    private fun postgresPrimaryKeys(dataSource: DataSource): Map<String, Set<String>> =
        dataSource.connection.use { conn ->
            val keys = mutableMapOf<String, MutableSet<String>>()
            conn
                .createStatement()
                .executeQuery(
                    """
                    SELECT t.relname, a.attname
                    FROM pg_index i
                    JOIN pg_class t ON t.oid = i.indrelid
                    JOIN pg_namespace n ON n.oid = t.relnamespace
                    JOIN pg_attribute a ON a.attrelid = t.oid AND a.attnum = ANY (i.indkey)
                    WHERE n.nspname = 'public' AND i.indisprimary
                    """.trimIndent(),
                ).use { rs ->
                    while (rs.next()) keys.getOrPut(rs.getString(1)) { mutableSetOf() } += rs.getString(2)
                }
            keys
        }

    /** Table name to its primary-key columns (`PRAGMA table_info` pk > 0). */
    private fun sqlitePrimaryKeys(driver: SqlDriver): Map<String, Set<String>> =
        ECR_TABLES.associateWith { table ->
            driver
                .executeQuery(null, "PRAGMA table_info('$table')", { cursor ->
                    val columns = mutableSetOf<String>()
                    while (cursor.next().value) if (cursor.getLong(5)!! > 0) columns += cursor.getString(1)!!
                    QueryResult.Value(columns)
                }, 0)
                .value
        }

    private companion object {
        /** The 45 tables the ecr area owns, by SQL name. */
        val OWNED_TABLES: List<String> =
            listOf(
                "bill_number_sequence",
                "bill",
                "bill_vat_detail",
                "card_settlement_detail",
                "card_settlement",
                "card_terminal",
                "card_transaction",
                "customer_addresses",
                "customers",
                "opening_hours_override",
                "opening_hours",
                "cancellation",
                "item_extras",
                "item_transfer",
                "t_order_item",
                "order_number_sequence",
                "t_order",
                "payment",
                "payment_type",
                "vat",
                "pfand_type",
                "printer_location",
                "printer_setup",
                "print_job_history",
                "choice_group_option",
                "choice_group",
                "favourite_product",
                "product_category_printer_location",
                "product_category",
                "product_choice_group",
                "product_extras_assignment",
                "product_extras",
                "product",
                "bill_promotion",
                "promotion",
                "reservation_rules",
                "reservation_table_assignments",
                "reservations",
                "combinable_tables",
                "location_types",
                "room_element",
                "r_table",
                "table_session",
                "voucher_redeem",
                "voucher",
            )

        /**
         * Tables other areas own; each stub carries the key column the ecr tables reference and the few columns an ecr
         * query reads (`tse_transaction.transaction_number`, `tax_group.vat_id`, `zbon.end_time`, `employees.username` and
         * `employees.employee_number`).
         */
        val STUB_TABLES: Set<String> = EcrSqliteStubs.TABLES

        /** The 45 ecr tables by SQL name, and the stubs. */
        val ECR_TABLES: List<String> = OWNED_TABLES + STUB_TABLES

        /** The table names of the fresh-install baseline snapshot (`db/baseline/postgres-baseline.schema.txt`), no database started. */
        fun baselineTables(): Set<String> {
            val snapshot =
                requireNotNull(EcrSchemaParityTest::class.java.classLoader.getResource(BASELINE_SNAPSHOT)) {
                    "$BASELINE_SNAPSHOT is not on the test classpath"
                }.readText()
            return snapshot
                .lineSequence()
                .filter { it.startsWith("column ") }
                .map { it.removePrefix("column ").substringBefore('.') }
                .toSet()
        }

        const val BASELINE_SNAPSHOT = "db/baseline/postgres-baseline.schema.txt"

        /** The tables keyed by more than one column (no id); the schemas keep the former Exposed-style constraint names. */
        val COMPOSITE_KEYS =
            mapOf(
                "choice_group_option" to setOf("group_id", "option_id"),
                "product_choice_group" to setOf("product_id", "group_id"),
                "product_extras_assignment" to setOf("product_id", "extras_id"),
                "product_category_printer_location" to setOf("product_category_id", "printer_location_id"),
                "combinable_tables" to setOf("table_a_id", "table_b_id"),
            )

        /**
         * Every SQLite column whose logical type is not its declared storage type: timestamps, dates, decimals,
         * uuids and JSON on TEXT, booleans on INTEGER. The REAL (float) columns need no entry (`float`
         * comes from the declared type), nor do the TIME columns (`text` on both engines).
         */
        val SQLITE_FAMILIES: Map<String, String> =
            buildMap {
                put("vat.vat_rate", "decimal")

                listOf("is_cash", "is_voucher", "creates_receivable", "is_active").forEach { put("payment_type.$it", "boolean") }
                put("payment_type.updated_at", "timestamp")

                put("pfand_type.deposit_value", "decimal")
                put("pfand_type.is_active", "boolean")
                listOf("created_at", "updated_at").forEach { put("pfand_type.$it", "timestamp") }

                listOf("is_virtual", "is_takeaway", "is_system").forEach { put("location_types.$it", "boolean") }
                listOf("created_at", "updated_at").forEach { put("location_types.$it", "timestamp") }

                put("opening_hours.is_closed", "boolean")
                put("opening_hours.created_at", "timestamp")

                put("opening_hours_override.override_date", "date")
                put("opening_hours_override.is_closed", "boolean")
                put("opening_hours_override.created_at", "timestamp")

                put("product_category.is_active", "boolean")
                put("product_category.sort_position", "decimal")
                put("product_category.updated_at", "timestamp")

                put("product.price", "decimal")
                listOf("is_active", "is_deposit", "is_deposit_return", "allow_custom_price").forEach { put("product.$it", "boolean") }
                put("product.updated_at", "timestamp")

                put("product_extras.price", "decimal")
                put("product_extras.is_active", "boolean")
                put("product_extras.updated_at", "timestamp")

                put("choice_group.is_active", "boolean")
                put("choice_group.updated_at", "timestamp")

                put("choice_group_option.price_delta", "decimal")
                put("choice_group_option.is_default", "boolean")
                put("choice_group_option.updated_at", "timestamp")

                put("product_choice_group.updated_at", "timestamp")

                put("product_extras_assignment.updated_at", "timestamp")

                listOf("total_revenue", "last_period_revenue").forEach { put("favourite_product.$it", "decimal") }

                put("printer_setup.default_printer", "boolean")

                listOf("print_bill", "is_active").forEach { put("printer_location.$it", "boolean") }

                put("print_job_history.printed_at", "timestamp")

                put("customers.customer_id", "uuid")
                listOf("marketing_consent", "data_processing_consent", "is_active").forEach { put("customers.$it", "boolean") }
                listOf("last_purchase_at", "created_at", "updated_at").forEach { put("customers.$it", "timestamp") }

                listOf("address_id", "customer_id").forEach { put("customer_addresses.$it", "uuid") }
                put("customer_addresses.is_default", "boolean")
                listOf("latitude", "longitude").forEach { put("customer_addresses.$it", "decimal") }
                listOf("created_at", "updated_at").forEach { put("customer_addresses.$it", "timestamp") }

                put("r_table.created_at", "timestamp")
                listOf("is_active", "is_system").forEach { put("r_table.$it", "boolean") }

                listOf("employee_id", "customer_id", "delivery_address_id").forEach { put("table_session.$it", "uuid") }
                listOf("start_time", "end_time").forEach { put("table_session.$it", "timestamp") }
                listOf("completed", "is_training", "delivery").forEach { put("table_session.$it", "boolean") }

                listOf("created_at", "updated_at").forEach { put("room_element.$it", "timestamp") }

                put("t_order.employee_id", "uuid")
                put("t_order.order_time", "timestamp")
                put("t_order.order_total", "decimal")
                put("t_order.is_training", "boolean")

                // The zbon stub's close, which the statistics window attributes a bill by.
                put("zbon.end_time", "timestamp")

                put("bill.employee_id", "uuid")
                listOf("bill_amount", "discount_amount", "promotion_amount", "paid_amount", "tips").forEach { put("bill.$it", "decimal") }
                listOf("start_time", "end_time").forEach { put("bill.$it", "timestamp") }
                put("bill.is_training", "boolean")

                listOf("unit_price", "final_price", "discount").forEach { put("t_order_item.$it", "decimal") }
                listOf("custom_price", "take_away", "transferred").forEach { put("t_order_item.$it", "boolean") }
                put("t_order_item.timestamp", "timestamp")

                listOf("vat_amount", "net_amount", "total_amount").forEach { put("bill_vat_detail.$it", "decimal") }

                put("payment.amount", "decimal")
                listOf("payment_time", "refund_time").forEach { put("payment.$it", "timestamp") }
                put("payment.creates_receivable", "boolean")

                put("item_extras.price_delta_snapshot", "decimal")

                put("item_transfer.order_item_ids", "json")
                put("item_transfer.employee_id", "uuid")
                put("item_transfer.transfer_time", "timestamp")

                put("cancellation.user_mapping_id", "uuid")
                put("cancellation.created_at", "timestamp")
                put("cancellation.is_training", "boolean")

                put("promotion.discount_value", "decimal")
                listOf("is_multi_use", "combinable", "is_active").forEach { put("promotion.$it", "boolean") }
                listOf("valid_from", "valid_until", "created_at").forEach { put("promotion.$it", "timestamp") }
                put("promotion.created_by", "uuid")

                put("bill_promotion.deducted_amount", "decimal")
                put("bill_promotion.applied_by", "uuid")
                put("bill_promotion.applied_at", "timestamp")

                listOf("original_value", "remaining_value").forEach { put("voucher.$it", "decimal") }
                listOf("created_at", "fully_redeemed_at", "invalidated_at").forEach { put("voucher.$it", "timestamp") }

                put("voucher_redeem.redeem_amount", "decimal")
                put("voucher_redeem.redeemed_at", "timestamp")

                listOf("is_active", "is_connected", "is_busy").forEach { put("card_terminal.$it", "boolean") }
                listOf("created_at", "updated_at").forEach { put("card_terminal.$it", "timestamp") }

                listOf("settlement_time", "created_at").forEach { put("card_settlement.$it", "timestamp") }
                put("card_settlement.success", "boolean")

                listOf("transaction_time", "created_at").forEach { put("card_transaction.$it", "timestamp") }

                listOf("customer_id", "created_by", "updated_by").forEach { put("reservations.$it", "uuid") }
                put("reservations.reservation_date", "date")
                listOf("created_at", "updated_at").forEach { put("reservations.$it", "timestamp") }

                put("reservation_rules.rule_date", "date")
                put("reservation_rules.created_at", "timestamp")

                put("reservation_table_assignments.assigned_by", "uuid")
                put("reservation_table_assignments.assigned_at", "timestamp")
                put("employees.employee_id", "uuid")
            }
    }
}
