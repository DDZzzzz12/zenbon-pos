package org.example.project.database.boot

import org.example.project.database.FlywayConfig
import org.example.project.database.PostgresBaseline
import org.example.project.database.SchemaDriftCheck
import org.example.project.database.SchemaFingerprint
import org.slf4j.LoggerFactory
import javax.sql.DataSource

/**
 * Brings the schema of the database behind [dataSource] to the state this build expects, in the one order that is safe.
 * Seeds are NOT part of it: they run after this returns, so they never see an incomplete schema.
 *
 * Order and crash windows (step 5 S6):
 * - [BootState.Fresh]: the baseline first (one transaction: all tables or none), only then Flyway's baseline row
 *   ([FlywayConfig.baselineAtLatest]). Never the other way round: a history row without tables would make Flyway believe
 *   an empty database is current. A crash between the two leaves tables without history; the next boot reads that as
 *   [BootState.Adopt] (zero drift from the baseline) and runs only `baselineAtLatest`, so the re-run is safe.
 * - [BootState.Adopt]: Flyway baseline only; no table, row or column of the schema is touched. A history table that
 *   exists but holds no row (Flyway created it and the boot died before its baseline row) is dropped first, because
 *   Flyway refuses to baseline into an existing empty one; it is Flyway's own bookkeeping and holds nothing to lose.
 * - [BootState.Existing]: Flyway migrate (when [runMigrations]), then the report-only drift check. Nothing is repaired.
 * - [BootState.Refuse]: [StartupRefused] with the [SchemaRefusalMessage]; nothing is written.
 *
 * With `runMigrations = false` (tests that want the schema without Flyway bookkeeping) no Flyway call is made at all.
 */
object BootSchema {
    private val logger = LoggerFactory.getLogger(BootSchema::class.java)

    /** Prepares the schema and returns the state the database was in. */
    fun prepare(
        dataSource: DataSource,
        runMigrations: Boolean,
    ): BootState {
        val state = BootState.of(dataSource)
        when (state) {
            BootState.Fresh -> {
                logger.info("Fresh database detected: applying the baseline schema")
                PostgresBaseline.apply(dataSource)
                if (runMigrations) FlywayConfig.baselineAtLatest(dataSource)
            }
            BootState.Adopt -> {
                logger.warn("Tables without Flyway history, equal to the baseline: adopting the database (Flyway baseline only)")
                if (runMigrations) {
                    dropEmptyHistoryTable(dataSource)
                    FlywayConfig.baselineAtLatest(dataSource)
                }
                SchemaDriftCheck.run(dataSource)
            }
            BootState.Existing -> {
                if (runMigrations) {
                    logger.info("Running Flyway migrations on the existing database...")
                    FlywayConfig.migrate(dataSource)
                }
                SchemaDriftCheck.run(dataSource)
            }
            is BootState.Refuse -> {
                logger.error("Refusing to start: tables without Flyway history that differ from the baseline: {}", state.differences)
                throw StartupRefused(SchemaRefusalMessage.render(state.differences), state.differences)
            }
        }
        return state
    }

    /** Drops `flyway_schema_history` when, and only when, it has no row (checked in the same transaction). */
    private fun dropEmptyHistoryTable(dataSource: DataSource) {
        dataSource.connection.use { conn ->
            val autoCommit = conn.autoCommit
            conn.autoCommit = false
            try {
                if (!historyTableExists(conn)) return
                val rows = rowCount(conn)
                if (rows == 0L) {
                    logger.warn("Dropping the empty {} left by an interrupted Flyway baseline", SchemaFingerprint.FLYWAY_HISTORY)
                    conn.createStatement().use { it.execute("DROP TABLE ${SchemaFingerprint.FLYWAY_HISTORY}") }
                }
                conn.commit()
            } catch (e: Exception) {
                conn.rollback()
                throw e
            } finally {
                conn.autoCommit = autoCommit
            }
        }
    }

    private fun historyTableExists(conn: java.sql.Connection): Boolean =
        conn.metaData.getTables(null, conn.schema, SchemaFingerprint.FLYWAY_HISTORY, arrayOf("TABLE")).use { it.next() }

    private fun rowCount(conn: java.sql.Connection): Long =
        conn.createStatement().use { st ->
            st.executeQuery("SELECT count(*) FROM ${SchemaFingerprint.FLYWAY_HISTORY}").use { rs ->
                rs.next()
                rs.getLong(1)
            }
        }
}
