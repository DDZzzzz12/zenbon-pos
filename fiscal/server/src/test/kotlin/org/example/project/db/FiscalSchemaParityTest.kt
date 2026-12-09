package org.example.project.db

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import org.example.project.database.PostgresBaseline
import org.example.project.db.testing.EmbeddedPostgresServer
import org.example.project.db.testing.SchemaParity
import org.example.project.db.testing.SchemaSnapshot
import org.example.project.db.testing.SqliteTestFile
import org.example.project.fiscal.db.FiscalDatabase
import org.example.project.fiscal.db.FiscalDecimalScales
import org.example.project.fiscal.db.FiscalSqliteStubs
import java.sql.SQLException
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Proves the three fiscal schemas agree: the SQLite schema the code is generated from (`:fiscal-sqldelight`),
 * the Postgres check schema (`:fiscal-pgcheck`, plus the two self-referencing FKs [FiscalPgSchema] adds) and
 * the schema a fresh install actually creates (the fresh-install baseline, `db/baseline/postgres-baseline.sql`, read for
 * the 17 fiscal tables and the stubs) — columns, families, nullability, defaults, unique sets and primary keys.
 *
 * The parity tool compares families, nullability, defaults and unique sets. What it does not see is checked
 * here directly: varchar lengths, decimal precision and scale (`information_schema.columns`), the
 * self-referencing FKs (`pg_constraint`), every FK's column, target and ON DELETE action on all three schemas
 * (`pg_constraint` against SQLite's `PRAGMA foreign_key_list`), the definitions of the four PostgreSQL-only indexes (`pg_indexes`),
 * and on SQLite the behaviour of the partial unique indexes and the descending key of the latest-close index.
 *
 * Manual step, not automated: a deliberately invalid Postgres query must fail the check module. Break a
 * query in a `.sq` file under `fiscal/sqldelight/sql/queries/` (e.g. use a column that does not exist), run
 * `./gradlew :fiscal-pgcheck:generateMainFiscalDatabaseInterface` and expect it to fail;
 * `:fiscal-sqldelight:jvmTest` depends on that task, so the tests fail too.
 */
class FiscalSchemaParityTest {
    /** A copy of the fresh-install baseline (`db/baseline/postgres-baseline.sql`), the whole installation's schema. */
    private fun productionSchema(): DataSource = EmbeddedPostgresServer.newDatabaseFromTemplate("baseline", PostgresBaseline::apply)

    private fun checkSchemaDatabase(): DataSource {
        val dataSource = EmbeddedPostgresServer.newDatabase()
        FiscalPgSchema.create(dataSource)
        return dataSource
    }

    @Test
    fun `every listed fiscal table is a table of the fresh-install baseline`() {
        assertEquals(17, OWNED_TABLES.toSet().size, "the owned-table list has a duplicate or lost a table")
        val baseline = baselineTables()
        assertTrue(baseline.size >= 110, "the baseline snapshot lists only ${baseline.size} tables")
        assertEquals(emptyList<String>(), FISCAL_TABLES.filter { it !in baseline }, "listed tables missing in the baseline")
    }

    @Test
    fun `production schema matches the Postgres check schema`() {
        val productionDb = productionSchema()
        val checkDb = checkSchemaDatabase()
        val production = SchemaSnapshot.ofPostgres(productionDb).associateBy { it.name }
        val check = SchemaSnapshot.ofPostgres(checkDb)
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
        FISCAL_TABLES.filter { it !in checkNames }.forEach { diffs += "table $it: missing in check schema" }
        // The two FKs FiscalPgSchema adds back: same names and definitions as production. Only the fiscal tables':
        // production is the whole installation (bill, sales_invoice, bank_statement, ... reference themselves too).
        val owned = FISCAL_TABLES.filter { it !in STUB_TABLES }.toSet()
        val productionSelfFks = selfReferencingFks(productionDb).filterKeys { it.first in owned }.mapKeys { it.key.second }
        if (productionSelfFks.keys != FiscalPgSchema.SELF_REFERENCING_FKS.keys) {
            diffs += "self-referencing FKs: production=${productionSelfFks.keys} helper=${FiscalPgSchema.SELF_REFERENCING_FKS.keys}"
        }
        val checkSelfFks = selfReferencingFks(checkDb).mapKeys { it.key.second }
        if (checkSelfFks != productionSelfFks) diffs += "self-referencing FKs: check=$checkSelfFks production=$productionSelfFks"
        assertEquals(emptyList<String>(), diffs)
    }

    @Test
    fun `SQLite schema matches the production schema`() {
        withSqliteSchema { driver ->
            val sqlite = SchemaSnapshot.ofSqlite(driver)
            val sqliteNames = sqlite.map { it.name }.toSet()
            assertEquals(emptyList<String>(), FISCAL_TABLES.filter { it !in sqliteNames }, "tables missing in the SQLite schema")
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
        for (table in FISCAL_TABLES - STUB_TABLES) {
            val expected = production[table]
            if (check[table] != expected) diffs += "$table: primary key check=${check[table]} production=$expected"
            if (sqlite[table] != expected) diffs += "$table: primary key sqlite=${sqlite[table]} production=$expected"
        }
        if (production["zbon"] != setOf("zbon_id")) diffs += "zbon: primary key production=${production["zbon"]} expected=[zbon_id]"
        val composite = production.filterKeys { it in FISCAL_TABLES }.filterValues { it.size > 1 }
        if (composite.isNotEmpty()) diffs += "composite primary keys: production=$composite expected none"
        assertEquals(emptyList<String>(), diffs)
    }

    @Test
    fun `Postgres check schema carries production's lengths, precision and scale`() {
        val owned = FISCAL_TABLES.filter { it !in STUB_TABLES }.toSet()
        val production = columnSizes(productionSchema()).filterKeys { it.substringBefore('.') in owned }
        val check = columnSizes(checkSchemaDatabase()).filterKeys { it.substringBefore('.') in owned }
        assertEquals(
            owned.size,
            production.keys
                .map { it.substringBefore('.') }
                .toSet()
                .size,
            "production lacks a fiscal table",
        )
        assertEquals(production.toSortedMap(), check.toSortedMap())
    }

    @Test
    fun `the four PostgreSQL-only indexes have production's definition`() {
        val productionDb = productionSchema()
        val checkDb = checkSchemaDatabase()
        for (index in POSTGRES_ONLY_INDEXES) {
            val production = indexDefinition(productionDb, index)
            assertNotNull(production, "production has no $index")
            assertEquals(production, indexDefinition(checkDb, index), index)
        }
    }

    @Test
    fun `foreign keys and their ON DELETE actions match on all three schemas`() {
        val owned = FISCAL_TABLES.filter { it !in STUB_TABLES }.toSet()
        val production = postgresForeignKeys(productionSchema()).filter { it.substringBefore('.') in owned }.toSet()
        assertTrue(
            "kassenbuch_header.linked_document_id -> documents.id ON DELETE RESTRICT" in production,
            "production lost the cross-area FK kassenbuch_header.linked_document_id",
        )
        val check = postgresForeignKeys(checkSchemaDatabase()).filter { it.substringBefore('.') in owned }.toSet()
        val sqlite = withSqliteSchema { driver -> sqliteForeignKeys(driver, owned) }
        assertEquals(
            owned,
            production.map { it.substringBefore('.') }.toSet() + TABLES_WITHOUT_FKS,
            "production FKs: a fiscal table carries none, or TABLES_WITHOUT_FKS is stale",
        )
        assertEquals(production.sorted(), check.sorted(), "Postgres check schema vs production")
        assertEquals(production.sorted(), sqlite.sorted(), "SQLite schema vs production")
    }

    @Test
    fun `on SQLite the partial unique indexes refuse only the rows they cover`() {
        withSqliteSchema { driver ->
            fun exec(sql: String) = driver.execute(null, sql, 0)

            // One live TSE transaction per Vorgang; superseded rows and rows without a reference do not count.
            exec(tseTransaction(referenceId = "'R1'", state = "SUPERSEDED"))
            exec(tseTransaction(referenceId = "'R1'", state = "FINISHED"))
            assertFailsWith<SQLException> { exec(tseTransaction(referenceId = "'R1'", state = "FINISHED")) }
            exec(tseTransaction(referenceId = "NULL", state = "FINISHED"))
            exec(tseTransaction(referenceId = "NULL", state = "FINISHED"))

            // At most one correction per superseded explanation; plain entries (NULL) never collide.
            exec(tseExplanation(supersedesId = "1"))
            assertFailsWith<SQLException> { exec(tseExplanation(supersedesId = "1")) }
            exec(tseExplanation(supersedesId = "NULL"))
            exec(tseExplanation(supersedesId = "NULL"))

            // One fiscal cash book per shop; non-fiscal books are unlimited.
            exec("INSERT INTO shop_info (shop_id) VALUES (1)")
            exec(cashBook(isFiscal = 1))
            assertFailsWith<SQLException> { exec(cashBook(isFiscal = 1)) }
            exec(cashBook(isFiscal = 0))
            exec(cashBook(isFiscal = 0))

            // One Beleg-Nr per cash book (V139); the same number in another book is fine.
            exec(kassenbuchHeader(cashBookId = 1, belegNr = "2026-11-0001"))
            assertFailsWith<SQLException> { exec(kassenbuchHeader(cashBookId = 1, belegNr = "2026-11-0001")) }
            exec(kassenbuchHeader(cashBookId = 2, belegNr = "2026-11-0001"))
            exec(kassenbuchHeader(cashBookId = 1, belegNr = "2026-11-0002"))
        }
    }

    @Test
    fun `on SQLite the latest-close index orders period_end descending`() {
        val descending =
            withSqliteSchema { driver ->
                driver
                    .executeQuery(null, "PRAGMA index_xinfo('idx_cash_book_close_book')", { cursor ->
                        val columns = mutableMapOf<String, Long>()
                        // index_xinfo: seqno, cid, name, desc, coll, key.
                        while (cursor.next().value) cursor.getString(2)?.let { columns[it] = cursor.getLong(3)!! }
                        QueryResult.Value(columns)
                    }, 0)
                    .value
            }
        assertEquals(mapOf("cash_book_id" to 0L, "period_end" to 1L), descending)
    }

    private fun <T> withSqliteSchema(block: (SqlDriver) -> T): T =
        SqliteTestFile().use { file ->
            JdbcSqliteDriver("jdbc:sqlite:${file.path}").use { driver ->
                FiscalDatabase.Schema.create(driver)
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
        FISCAL_TABLES.associateWith { table ->
            driver
                .executeQuery(null, "PRAGMA table_info('$table')", { cursor ->
                    val columns = mutableSetOf<String>()
                    while (cursor.next().value) if (cursor.getLong(5)!! > 0) columns += cursor.getString(1)!!
                    QueryResult.Value(columns)
                }, 0)
                .value
        }

    /**
     * Every single-column FK of the public schema as `table.column -> target.column ON DELETE action`, read
     * from `pg_constraint` (`confdeltype`: a NO ACTION, r RESTRICT, c CASCADE, n SET NULL, d SET DEFAULT).
     */
    private fun postgresForeignKeys(dataSource: DataSource): List<String> =
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement
                    .executeQuery(
                        """
                        SELECT src.relname, sa.attname, tgt.relname, ta.attname, c.confdeltype
                        FROM pg_constraint c
                        JOIN pg_class src ON src.oid = c.conrelid
                        JOIN pg_class tgt ON tgt.oid = c.confrelid
                        JOIN pg_namespace n ON n.oid = src.relnamespace
                        JOIN pg_attribute sa ON sa.attrelid = c.conrelid AND sa.attnum = c.conkey[1]
                        JOIN pg_attribute ta ON ta.attrelid = c.confrelid AND ta.attnum = c.confkey[1]
                        WHERE c.contype = 'f' AND n.nspname = 'public'
                        """.trimIndent(),
                    ).use { rs ->
                        buildList {
                            while (rs.next()) {
                                val action = PG_DELETE_ACTIONS.getValue(rs.getString(5))
                                add("${rs.getString(1)}.${rs.getString(2)} -> ${rs.getString(3)}.${rs.getString(4)} ON DELETE $action")
                            }
                        }
                    }
            }
        }

    /** The same shape as [postgresForeignKeys], from `PRAGMA foreign_key_list` of each of [tables]. */
    private fun sqliteForeignKeys(
        driver: SqlDriver,
        tables: Set<String>,
    ): List<String> =
        tables.flatMap { table ->
            driver
                .executeQuery(null, "PRAGMA foreign_key_list('$table')", { cursor ->
                    // foreign_key_list: id, seq, table, from, to, on_update, on_delete, match.
                    val keys = mutableListOf<String>()
                    while (cursor.next().value) {
                        keys += "$table.${cursor.getString(3)} -> ${cursor.getString(2)}.${cursor.getString(4)} ON DELETE ${cursor.getString(6)}"
                    }
                    QueryResult.Value(keys)
                }, 0)
                .value
        }

    /** (table, constraint name) to definition of every FK whose table references itself. */
    private fun selfReferencingFks(dataSource: DataSource): Map<Pair<String, String>, String> =
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement
                    .executeQuery(
                        "SELECT conrelid::regclass::text, conname, pg_get_constraintdef(oid) FROM pg_constraint " +
                            "WHERE contype = 'f' AND conrelid = confrelid ORDER BY conname",
                    ).use { rs -> buildMap { while (rs.next()) put(rs.getString(1) to rs.getString(2), rs.getString(3)) } }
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

    private fun tseTransaction(
        referenceId: String,
        state: String,
    ): String = "INSERT INTO tse_transaction (reference_id, entity_type, state) VALUES ($referenceId, 'BILL', '$state')"

    private fun tseExplanation(supersedesId: String): String =
        "INSERT INTO tse_explanation (tse_serial_hex, tanr_from, tanr_to, category, text, \"source\", created_at, supersedes_id) " +
            "VALUES ('AA', 1, 1, 'OTHER', 'why', 'MANUAL', '$TIMESTAMP', $supersedesId)"

    private fun kassenbuchHeader(
        cashBookId: Long,
        belegNr: String,
    ): String =
        "INSERT INTO kassenbuch_header (shop_id, cash_book_id, employee_id, entry_type, beleg_nr, beleg_datum, belegtext, " +
            "total_amount, current_balance, created_at) VALUES (1, $cashBookId, '00000000-0000-0000-0000-000000000001', " +
            "'EINLAGE', '$belegNr', '20.11.2026', 'Einlage', '10.0000', '10.0000', '$TIMESTAMP')"

    private fun cashBook(isFiscal: Int): String =
        "INSERT INTO cash_book (shop_id, \"name\", is_fiscal, datev_account, created_at) VALUES (1, 'Kasse', $isFiscal, '1000', '$TIMESTAMP')"

    private companion object {
        /** A timestamp as LocalDateTimeTextAdapter writes it. */
        const val TIMESTAMP = "2026-11-13T10:00:00.000000"

        /** The partial and functional indexes whose PostgreSQL definitions (`pg_indexes`) production and the check schema must share. */
        val POSTGRES_ONLY_INDEXES =
            listOf(
                "tse_transaction_one_live_per_vorgang",
                "tse_explanation_one_correction_per_entry",
                "idx_cash_book_one_fiscal_per_shop",
                "idx_cash_book_close_book",
            )

        /** `pg_constraint.confdeltype` to the action name SQLite's `foreign_key_list` reports. */
        val PG_DELETE_ACTIONS =
            mapOf("a" to "NO ACTION", "r" to "RESTRICT", "c" to "CASCADE", "n" to "SET NULL", "d" to "SET DEFAULT")

        /** Fiscal tables that reference no other table, so the FK test notices a table losing all of its FKs. */
        val TABLES_WITHOUT_FKS = setOf("tse_transaction", "tse_explanation", "tse_export_archive")

        /**
         * Tables other areas own. The first five stubs carry only the key column the fiscal tables reference; bill,
         * t_order and cancellation carry their key and the three columns `SimulatedSignature.sq` reads.
         */
        val STUB_TABLES: Set<String> = FiscalSqliteStubs.TABLES

        /** The 17 tables the fiscal area owns, by SQL name. */
        val OWNED_TABLES: List<String> =
            listOf(
                "tse_transaction",
                "tse_signing_queue",
                "tse_late_signing",
                "tse_explanation",
                "tse_export_archive",
                "zbon",
                "zbon_stamm_terminals",
                "zbon_payment_summary",
                "zbon_promotion_summary",
                "tax_group",
                "employee_zbon_summary",
                "employee_zbon_payment_breakdown",
                "cash_book",
                "kassenbuch_header",
                "kassenbuch_line_item",
                "employee_tip_payout",
                "cash_book_close",
            )

        /** The 17 fiscal tables by SQL name, and the stubs. */
        val FISCAL_TABLES: List<String> = OWNED_TABLES + STUB_TABLES

        /** The table names of the fresh-install baseline snapshot (`db/baseline/postgres-baseline.schema.txt`), no database started. */
        fun baselineTables(): Set<String> {
            val snapshot =
                requireNotNull(FiscalSchemaParityTest::class.java.classLoader.getResource(BASELINE_SNAPSHOT)) {
                    "$BASELINE_SNAPSHOT is not on the test classpath"
                }.readText()
            return snapshot
                .lineSequence()
                .filter { it.startsWith("column ") }
                .map { it.removePrefix("column ").substringBefore('.') }
                .toSet()
        }

        const val BASELINE_SNAPSHOT = "db/baseline/postgres-baseline.schema.txt"

        /**
         * Every SQLite column whose logical type is not its declared storage type: timestamps, dates, decimals
         * and uuids on TEXT, booleans on INTEGER.
         */
        val SQLITE_FAMILIES: Map<String, String> =
            buildMap {
                FiscalDecimalScales.ALL.keys.forEach { put(it, "decimal") }

                fun family(
                    family: String,
                    table: String,
                    vararg columns: String,
                ) = columns.forEach { put("$table.$it", family) }
                family("timestamp", "tse_transaction", "start_time", "end_time")
                family("timestamp", "tse_signing_queue", "created_at", "last_attempt_at", "signed_at", "next_retry_at")
                family("timestamp", "tse_late_signing", "queued_at", "signed_at", "abandoned_at", "failed_at")
                family("timestamp", "tse_explanation", "created_at")
                family("timestamp", "tse_export_archive", "created_at")
                family("timestamp", "zbon", "start_time", "end_time", "created_at", "stamm_kasse_snapshot_at")
                family("timestamp", "zbon_promotion_summary", "created_at")
                family("timestamp", "employee_zbon_summary", "created_at")
                family("timestamp", "employee_tip_payout", "created_at")
                family("timestamp", "kassenbuch_header", "created_at")
                family("timestamp", "cash_book", "created_at")
                family("timestamp", "cash_book_close", "closed_at")
                family("timestamp", "bill", "end_time")
                family("timestamp", "t_order", "order_time")
                family("timestamp", "cancellation", "created_at")

                family("date", "cash_book_close", "period_start", "period_end")

                family("uuid", "zbon", "employee_id")
                family("uuid", "employee_zbon_summary", "employee_id")
                family("uuid", "employee_tip_payout", "employee_id", "created_by_employee_id")
                family("uuid", "kassenbuch_header", "employee_id")
                family("uuid", "cash_book_close", "closed_by")
                family("uuid", "employees", "employee_id")

                family("boolean", "cash_book", "is_fiscal", "is_active")
                family("boolean", "kassenbuch_header", "is_locked", "is_zbon_aggregate")
            }
    }
}
