package org.example.project.database.boot

import org.example.project.database.SchemaDriftCheck
import org.example.project.database.SchemaFingerprint
import org.slf4j.LoggerFactory
import javax.sql.DataSource

/**
 * What a database looks like at boot, and therefore what the server may do to it (step 5 S6, user decision 2026-11-22).
 *
 * | tables | Flyway history | state |
 * |---|---|---|
 * | none | none | [Fresh]: build the baseline, baseline Flyway, seed |
 * | some | rows | [Existing]: Flyway migrate, report-only drift check, seed |
 * | some | none (or an empty table) and no drift from the baseline snapshot | [Adopt]: baseline Flyway only, seed |
 * | some | none (or an empty table) and any difference | [Refuse]: do not start |
 * | none | a history table | [Refuse]: Flyway bookkeeping without a schema is not a state the server can repair |
 *
 * "Tables" are the base tables of the connection's schema other than `flyway_schema_history`. The decision reads the
 * database and writes nothing.
 */
sealed interface BootState {
    /** An empty database: a fresh install. */
    data object Fresh : BootState

    /** The baseline schema without Flyway bookkeeping (a first boot that died between the baseline and its history row). */
    data object Adopt : BootState

    /** A database Flyway manages. */
    data object Existing : BootState

    /** A database the server must not touch; [differences] are the lines to show the operator. */
    data class Refuse(
        val differences: List<String>,
    ) : BootState

    companion object {
        private val logger = LoggerFactory.getLogger(BootState::class.java)

        /** The state of the database behind [dataSource]. */
        fun of(dataSource: DataSource): BootState {
            val inventory = dataSource.connection.use(::inventoryOf)
            return when {
                inventory.userTables == 0 && !inventory.historyTable -> Fresh
                inventory.userTables == 0 -> Refuse(listOf("${SchemaFingerprint.FLYWAY_HISTORY} exists, but no other table does"))
                inventory.historyRows > 0 -> Existing
                else -> adoptOrRefuse(dataSource)
            }
        }

        private fun adoptOrRefuse(dataSource: DataSource): BootState {
            val report =
                try {
                    SchemaDriftCheck.diff(expected = SchemaDriftCheck.snapshotLines(), actual = SchemaFingerprint.lines(dataSource))
                } catch (e: Exception) {
                    logger.error("Could not compare a database without Flyway history with the baseline", e)
                    return Refuse(listOf("the schema could not be compared with the baseline: ${e.message ?: e::class.simpleName}"))
                }
            return if (report.isClean) Adopt else Refuse(report.differences.map { it.text() })
        }

        private class Inventory(
            val userTables: Int,
            val historyTable: Boolean,
            val historyRows: Long,
        )

        private fun inventoryOf(conn: java.sql.Connection): Inventory {
            val names = mutableSetOf<String>()
            conn.metaData.getTables(null, conn.schema, "%", arrayOf("TABLE")).use { rs ->
                while (rs.next()) names += rs.getString("TABLE_NAME").lowercase()
            }
            val history = SchemaFingerprint.FLYWAY_HISTORY in names
            val rows =
                if (history) {
                    conn.createStatement().use { st ->
                        st.executeQuery("SELECT count(*) FROM ${SchemaFingerprint.FLYWAY_HISTORY}").use { rs -> if (rs.next()) rs.getLong(1) else 0L }
                    }
                } else {
                    0L
                }
            return Inventory(names.size - (if (history) 1 else 0), history, rows)
        }
    }
}
