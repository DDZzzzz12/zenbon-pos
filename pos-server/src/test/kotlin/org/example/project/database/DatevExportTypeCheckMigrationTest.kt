package org.example.project.database

import org.example.project.features.datevexportlog.domain.models.DatevExportType
import org.example.project.testutils.PostgresTestDatabase
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.sql.Connection
import java.sql.SQLException
import java.util.UUID
import kotlin.test.assertFailsWith

/**
 * V70 created `datev_export_log` with `chk_export_type`, which allows only the three export types of that time.
 * Fresh installs never run V70 (their schema is built and Flyway baselined at the latest version), so only installs
 * upgraded through V70 carry the constraint, and on them logging an `AR_LEDGER` or `BUCHUNGSSTAPEL_MIT_BELEGEN` export
 * fails. V141 drops it, so an upgraded install accepts every [DatevExportType], like a fresh one.
 *
 * **PostgreSQL only**: the former H2 suite built its schema without Flyway. Run with `:pos-server:postgresTest`. Both scripts
 * are read from the classpath, not restated, so the test follows the real files.
 */
@Tag("postgres")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("V141 drops V70's outdated export-type check — real PostgreSQL")
class DatevExportTypeCheckMigrationTest {
    private lateinit var pg: PostgresTestDatabase

    @BeforeAll
    fun start() {
        pg = PostgresTestDatabase.start()
    }

    @AfterAll
    fun stop() {
        if (::pg.isInitialized) pg.close()
    }

    @BeforeEach
    fun dropTable() {
        pg.dataSource.connection.use { c ->
            c.autoCommit = true
            c.exec("DROP TABLE IF EXISTS datev_export_log")
        }
    }

    private fun script(name: String): String =
        checkNotNull(javaClass.classLoader.getResource("db/migration/$name")) { "$name not on the test classpath" }.readText()

    private fun Connection.exec(sql: String) {
        createStatement().use { it.execute(sql) }
    }

    private fun Connection.log(type: String) =
        exec(
            "INSERT INTO datev_export_log (export_type, period_start, period_end, exported_by_user_id, file_hash, file_name, " +
                "row_count, entry_count) VALUES ('$type', TIMESTAMPTZ '2026-03-01 00:00', TIMESTAMPTZ '2026-04-01 00:00', " +
                "'${UUID.randomUUID()}', 'h', 'f.csv', 1, 1)",
        )

    @Test
    fun `an install upgraded through V70 refuses the newer export types until V141 runs`() {
        pg.dataSource.connection.use { c ->
            c.autoCommit = true
            c.exec(script(V70))
            assertFailsWith<SQLException>("V70's check should refuse AR_LEDGER") { c.log(DatevExportType.AR_LEDGER.name) }

            c.exec(script(V141))
            DatevExportType.entries.forEach { c.log(it.name) }
        }
    }

    @Test
    fun `V141 is a no-op on a schema without the check`() {
        pg.dataSource.connection.use { c ->
            c.autoCommit = true
            c.exec(script(V70))
            c.exec("ALTER TABLE datev_export_log DROP CONSTRAINT chk_export_type")
            c.exec(script(V141))
            DatevExportType.entries.forEach { c.log(it.name) }
        }
    }

    private companion object {
        const val V70 = "V70__add_datev_export_log.sql"
        const val V141 = "V141__datev_export_log_drop_export_type_check.sql"
    }
}
