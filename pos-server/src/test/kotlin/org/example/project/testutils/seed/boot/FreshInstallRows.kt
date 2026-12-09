package org.example.project.testutils.seed.boot

import kotlinx.coroutines.runBlocking
import org.example.project.database.BootSeeds
import org.example.project.database.FlywayConfig
import org.example.project.database.PostgresBaseline
import org.example.project.db.postgres.PostgresEngine
import org.example.project.testutils.SchemaDump
import java.sql.Connection
import javax.sql.DataSource

/**
 * What a freshly installed database holds, as text lines: the shared half of the step-5 S6 T5 oracle
 * (`FreshInstallSeedOracleTest`, which compares the old Exposed boot with the new one) and of the test that keeps the
 * new boot equal to the recorded `fresh-install-seed-rows.snapshot.txt`.
 *
 * The dump is exhaustive over rows that are deterministic and honest about the rest: for the seed tables every row with
 * every column, except timestamp columns (clock) and uuid columns (random, printed as `<uuid>`); for every other table
 * its row count; plus the sequences' last values and the schema itself.
 */
object FreshInstallRows {
    /** The seed tables dumped row by row (the brief's list plus `bank_account` and `employee_info`, which a shop's boot also writes). */
    val SEED_TABLES =
        listOf(
            "location_types",
            "permission_group",
            "permission_group_capability",
            "cash_book",
            "employees",
            "employee_info",
            "changelog_release",
            "flyway_schema_history",
            "bank_account",
        )

    private val EXCLUDED_COLUMNS = mapOf("flyway_schema_history" to setOf("installed_by", "execution_time"))

    /** The new boot on an empty database: baseline, Flyway baselined at the latest version, the seeds on the engine. */
    fun buildNew(
        dataSource: DataSource,
        shopBeforeSeeds: Boolean = false,
        shopBetweenBoots: Boolean = false,
    ) {
        PostgresBaseline.apply(dataSource)
        FlywayConfig.baselineAtLatest(dataSource)
        PostgresEngine(dataSource).use { engine ->
            if (shopBeforeSeeds) insertShop(dataSource)
            runBlocking { BootSeeds.bootstrapInitialData(engine) }
            if (shopBetweenBoots) {
                insertShop(dataSource)
                runBlocking { BootSeeds.bootstrapInitialData(engine) }
            }
        }
    }

    /** One `shop_info` row with an inline bank account, the shape both the Ladenkasse heal and the bank-account seed react to. */
    fun insertShop(dataSource: DataSource) {
        dataSource.connection.use { connection ->
            connection.createStatement().use {
                it.execute(
                    "INSERT INTO shop_info (shop_name, shop_address, shop_city, zip_code, shop_country, shop_phone, " +
                        "shop_bank_iban, shop_bank_bic, shop_bank_name, create_at) VALUES ('Oracle Shop', 'Teststrasse 1', 'Berlin', " +
                        "10115, 'DE', '+49 30 1', 'DE89370400440532013000', 'COBADEFFXXX', 'Testbank', TIMESTAMP '2026-01-01 00:00:00')",
                )
            }
        }
    }

    /** Schema, sequences, seed rows and the other tables' row counts of [dataSource], one line each. */
    fun dump(dataSource: DataSource): List<String> =
        dataSource.connection.use { connection ->
            val schema =
                (SchemaDump.postgresConstraints(connection) + SchemaDump.columnsAndIndexes(connection) + SchemaDump.foreignKeys(connection))
                    .map { "schema | $it" }
            schema + sequences(connection) + rowsAndCounts(connection)
        }

    /** Only the data lines (no schema), for a snapshot that must not repeat the schema snapshots. */
    fun dumpData(dataSource: DataSource): List<String> = dump(dataSource).filterNot { it.startsWith("schema | ") }

    private fun strings(
        connection: Connection,
        sql: String,
    ): List<String> =
        connection.createStatement().use { st ->
            st.executeQuery(sql).use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
        }

    private fun sequences(connection: Connection): List<String> =
        connection.createStatement().use { st ->
            st.executeQuery("SELECT sequencename, last_value FROM pg_sequences WHERE schemaname = 'public' ORDER BY sequencename").use { rs ->
                buildList { while (rs.next()) add("sequence | ${rs.getString(1)} = ${rs.getString(2)}") }
            }
        }

    private fun rowsAndCounts(connection: Connection): List<String> {
        val tables = strings(connection, "SELECT tablename FROM pg_tables WHERE schemaname = 'public' ORDER BY tablename")
        return tables.flatMap { table ->
            if (table in SEED_TABLES) seedRows(connection, table) else listOf("count | $table = ${count(connection, table)}")
        }
    }

    private fun count(
        connection: Connection,
        table: String,
    ): Long =
        connection.createStatement().use { st ->
            st.executeQuery("SELECT COUNT(*) FROM \"$table\"").use { rs ->
                rs.next()
                rs.getLong(1)
            }
        }

    private fun seedRows(
        connection: Connection,
        table: String,
    ): List<String> {
        val columns =
            connection.createStatement().use { st ->
                st
                    .executeQuery(
                        "SELECT column_name, data_type FROM information_schema.columns " +
                            "WHERE table_schema = 'public' AND table_name = '$table' ORDER BY column_name",
                    ).use { rs ->
                        buildList {
                            while (rs.next()) {
                                val name = rs.getString(1)
                                val type = rs.getString(2)
                                val skipped = type.startsWith("timestamp") || type.startsWith("time") || name in EXCLUDED_COLUMNS[table].orEmpty()
                                if (!skipped) add(name to type)
                            }
                        }
                    }
            }
        val rows =
            connection.createStatement().use { st ->
                st.executeQuery("SELECT ${columns.joinToString { "\"${it.first}\"::text" }} FROM \"$table\"").use { rs ->
                    buildList {
                        while (rs.next()) {
                            add(
                                columns.indices.joinToString(" | ") { i ->
                                    val (name, type) = columns[i]
                                    val value = if (type == "uuid") "<uuid>" else rs.getString(i + 1) ?: "NULL"
                                    "$name=$value"
                                },
                            )
                        }
                    }
                }
            }
        return listOf("count | $table = ${rows.size}") + rows.sorted().map { "row | $table | $it" }
    }
}
