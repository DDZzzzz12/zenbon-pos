package org.example.project.db

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import org.example.project.backoffice.db.BackofficeDatabase
import org.example.project.backoffice.db.BackofficeSqliteStubs
import org.example.project.database.PostgresBaseline
import org.example.project.db.testing.EmbeddedPostgresServer
import org.example.project.db.testing.SchemaParity
import org.example.project.db.testing.SchemaSnapshot
import org.example.project.db.testing.ScratchDdl
import org.example.project.db.testing.SqliteTestFile
import java.io.File
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Proves the three backoffice schemas agree: the SQLite schema the code is generated from
 * (`:backoffice-sqldelight`), the Postgres check schema (`:backoffice-pgcheck`) and the schema a fresh
 * install actually creates (the fresh-install baseline, `db/baseline/postgres-baseline.sql`, read for the
 * backoffice tables).
 *
 * Manual step, not automated: a deliberately invalid Postgres query must fail the check module. Break a
 * query in a `.sq` file under `backoffice/sqldelight/sql/queries/` (e.g. use a column that does not exist),
 * run `./gradlew :backoffice-pgcheck:generateMainBackofficeDatabaseInterface` and expect it to fail;
 * `:backoffice-sqldelight:jvmTest` depends on that task, so the tests fail too.
 */
class BackofficeSchemaParityTest {
    /** Absolute path, set by the `backoffice.pgSchema` system property of this module's test task. */
    private val checkSchema =
        File(requireNotNull(System.getProperty("backoffice.pgSchema")) { "system property backoffice.pgSchema is not set" })

    /** A copy of the fresh-install baseline (`db/baseline/postgres-baseline.sql`), the whole installation's schema. */
    private fun productionSchema(): DataSource = EmbeddedPostgresServer.newDatabaseFromTemplate("baseline", PostgresBaseline::apply)

    private fun checkSchemaDatabase(): DataSource {
        val dataSource = EmbeddedPostgresServer.newDatabase()
        dataSource.connection.use { it.createStatement().execute(ScratchDdl.fromSq(checkSchema)) }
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
        BACKOFFICE_TABLES.filter { it !in checkNames }.forEach { diffs += "table $it: missing in check schema" }
        assertEquals(emptyList<String>(), diffs)
    }

    @Test
    fun `SQLite schema matches the production schema`() {
        SqliteTestFile().use { file ->
            val driver = JdbcSqliteDriver("jdbc:sqlite:${file.path}")
            try {
                BackofficeDatabase.Schema.create(driver)
                val sqlite = SchemaSnapshot.ofSqlite(driver)
                val sqliteNames = sqlite.map { it.name }.toSet()
                assertEquals(emptyList<String>(), BACKOFFICE_TABLES.filter { it !in sqliteNames }, "tables missing in the SQLite schema")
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

    private companion object {
        val BACKOFFICE_TABLES =
            listOf(
                "export_definition",
                "export_definition_field",
                "time_entry",
                "time_break",
                "time_approval",
                "wage_type",
                "shop_info",
                "employees",
                "cost_center",
            )

        /** Stubs carry only the key column the backoffice tables reference; production has many more. */
        val STUB_TABLES: Set<String> = BackofficeSqliteStubs.TABLES

        /** Every SQLite column whose logical type is not its declared storage type. */
        val SQLITE_FAMILIES: Map<String, String> =
            buildMap {
                listOf("date_from", "date_to", "created_at", "updated_at").forEach { put("export_definition.$it", "timestamp") }

                listOf("id", "employee_id", "cost_center_id").forEach { put("time_entry.$it", "uuid") }
                put("time_entry.date", "date")
                listOf("clock_in", "clock_out", "created_at", "updated_at").forEach { put("time_entry.$it", "timestamp") }
                put("time_entry.manual_entry", "boolean")

                listOf("id", "time_entry_id").forEach { put("time_break.$it", "uuid") }
                listOf("break_start", "break_end").forEach { put("time_break.$it", "timestamp") }

                listOf("id", "employee_id", "approved_by").forEach { put("time_approval.$it", "uuid") }
                listOf("submitted_at", "approved_at").forEach { put("time_approval.$it", "timestamp") }

                put("wage_type.id", "uuid")
                put("wage_type.is_default", "boolean")

                put("employees.employee_id", "uuid")
                put("cost_center.id", "uuid")
            }
    }
}
