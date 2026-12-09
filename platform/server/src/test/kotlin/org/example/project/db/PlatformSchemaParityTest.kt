package org.example.project.db

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import org.example.project.database.PostgresBaseline
import org.example.project.db.testing.EmbeddedPostgresServer
import org.example.project.db.testing.SchemaParity
import org.example.project.db.testing.SchemaSnapshot
import org.example.project.db.testing.ScratchDdl
import org.example.project.db.testing.SqliteTestFile
import org.example.project.platform.db.PlatformDatabase
import java.io.File
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Proves the three platform schemas agree: the SQLite schema the code is generated from
 * (`:platform-sqldelight`), the Postgres check schema (`:platform-pgcheck`) and the schema a fresh
 * install actually creates (the fresh-install baseline, `db/baseline/postgres-baseline.sql`, read for the
 * platform tables).
 *
 * Manual step, not automated: a deliberately invalid Postgres query must fail the check module. Break a
 * query in a `.sq` file under `platform/sqldelight/sql/queries/` (e.g. use a column that does not exist), run
 * `./gradlew :platform-pgcheck:generateMainPlatformDatabaseInterface` and expect it to fail;
 * `:platform-sqldelight:jvmTest` depends on that task, so the tests fail too.
 */
class PlatformSchemaParityTest {
    /** Absolute path, set by the `platform.pgSchema` system property of this module's test task. */
    private val checkSchema =
        File(requireNotNull(System.getProperty("platform.pgSchema")) { "system property platform.pgSchema is not set" })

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
        PLATFORM_TABLES.filter { it !in checkNames }.forEach { diffs += "table $it: missing in check schema" }
        assertEquals(emptyList<String>(), diffs)
    }

    @Test
    fun `SQLite schema matches the production schema`() {
        SqliteTestFile().use { file ->
            val driver = JdbcSqliteDriver("jdbc:sqlite:${file.path}")
            try {
                PlatformDatabase.Schema.create(driver)
                val sqlite = SchemaSnapshot.ofSqlite(driver)
                val sqliteNames = sqlite.map { it.name }.toSet()
                assertEquals(emptyList<String>(), PLATFORM_TABLES.filter { it !in sqliteNames }, "tables missing in the SQLite schema")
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
        val PLATFORM_TABLES =
            listOf(
                "changelog_release",
                "update_settings",
                "scheduled_jobs",
                "job_executions",
                "refresh_tokens",
                "employees",
                "employee_info",
                "terminals",
                "entry_log",
                "transaction_audit_log",
                "shop_info",
                "shop_configuration",
                // slice D: terminal
                "terminal_pairing_codes",
                // slice E: employee
                "cost_center",
                "permission_group",
                "permission_group_capability",
                "employee_permission_group",
                "work_schedules",
            )

        /**
         * Tables whose check schema carries only some of the production columns. Empty since slices D and E
         * landed together: every platform table is now declared in full, so every column is compared.
         */
        val STUB_TABLES = emptySet<String>()

        private val CHANGELOG_JSON =
            listOf("highlights_en", "highlights_de", "highlights_zh", "known_issues_en", "known_issues_de", "known_issues_zh")

        /** Every SQLite column whose logical type is not its declared storage type. */
        val SQLITE_FAMILIES: Map<String, String> =
            buildMap {
                listOf("release_date", "applied_at", "created_at").forEach { put("changelog_release.$it", "timestamp") }
                CHANGELOG_JSON.forEach { put("changelog_release.$it", "json") }

                put("update_settings.auto_apply", "boolean")
                listOf("token_set_at", "last_checked_at", "updated_at").forEach { put("update_settings.$it", "timestamptz") }

                put("scheduled_jobs.id", "uuid")
                put("scheduled_jobs.enabled", "boolean")
                listOf("next_run_at", "last_run_at", "created_at", "updated_at").forEach { put("scheduled_jobs.$it", "timestamp") }

                put("job_executions.id", "uuid")
                put("job_executions.job_id", "uuid")
                listOf("started_at", "finished_at").forEach { put("job_executions.$it", "timestamp") }

                put("refresh_tokens.id", "uuid")
                put("refresh_tokens.employee_id", "uuid")
                listOf("issued_at", "expires_at", "revoked_at", "last_used_at").forEach { put("refresh_tokens.$it", "timestamp") }

                put("employees.employee_id", "uuid")
                put("employee_info.employee_id", "uuid")

                put("entry_log.employee_id", "uuid")
                put("entry_log.created_at", "timestamp")
                put("transaction_audit_log.amount_impact", "decimal")

                put("shop_info.restaurant_mode", "boolean")
                put("shop_info.kiosk_mode", "boolean")
                put("shop_info.create_at", "timestamp")
                put("shop_configuration.value", "json")
                put("shop_configuration.updated_at", "timestamp")

                // slice D: terminal
                listOf("device_token_expires_at", "bound_at", "registered_at", "last_seen_at").forEach { put("terminals.$it", "timestamp") }
                listOf("is_active", "tse_client_registered", "fiscal").forEach { put("terminals.$it", "boolean") }
                listOf("expires_at", "consumed_at", "created_at").forEach { put("terminal_pairing_codes.$it", "timestamp") }
                put("terminal_pairing_codes.register_tse_client", "boolean")
                // slice E: employee
                put("employees.default_cost_center_id", "uuid")
                listOf("created_at", "updated_at", "last_login").forEach { put("employees.$it", "timestamp") }
                listOf("training_mode", "in_rotation_pool").forEach { put("employees.$it", "boolean") }
                listOf("created_at", "updated_at").forEach { put("employee_info.$it", "timestamp") }
                listOf("date_of_birth", "hire_date").forEach { put("employee_info.$it", "date") }
                listOf("hourly_rate", "salary", "contracted_hours").forEach { put("employee_info.$it", "decimal") }
                put("cost_center.id", "uuid")
                put("cost_center.is_active", "boolean")
                listOf("is_system", "is_deletable").forEach { put("permission_group.$it", "boolean") }
                listOf("created_at", "updated_at").forEach { put("permission_group.$it", "timestamp") }
                put("employee_permission_group.employee_id", "uuid")
                put("work_schedules.id", "uuid")
                put("work_schedules.employee_id", "uuid")
                listOf("created_at", "updated_at").forEach { put("work_schedules.$it", "timestamp") }
            }
    }
}
