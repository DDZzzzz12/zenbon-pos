package org.example.project.features.customexport

import org.example.project.db.DatabaseEngine
import org.example.project.db.postgres.PostgresEngine

/**
 * Runs [ExportRunnerContract] on PostgreSQL, over the fresh-install baseline schema
 * ([ExportRunnerContract.productionDataSource], Decision 10). One database per test JVM, emptied before
 * each test.
 *
 * Foreign keys stay declared but are not enforced (`session_replication_role = replica` for the
 * database's connections): a fixture names only the rows an export reads, and the parents a production
 * row needs (a voucher's order item, a bill's table session) would otherwise have to be built for every
 * case. The SQLite mirror has no foreign keys either, so both legs hold the same rows.
 */
class ExportRunnerPostgresTest : ExportRunnerContract() {
    override fun newEngine(): DatabaseEngine {
        val dataSource = productionDataSource
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.execute(
                    "DO $$ BEGIN EXECUTE format('ALTER DATABASE %I SET session_replication_role = replica', current_database()); END $$",
                )
                val tables = (fixtureTables + BACKOFFICE_TABLES).sorted().joinToString(", ") { "\"$it\"" }
                statement.execute("TRUNCATE $tables CASCADE")
            }
        }
        return PostgresEngine(dataSource)
    }

    private companion object {
        /** What the service itself writes: the saved definitions. */
        val BACKOFFICE_TABLES = setOf("export_definition", "export_definition_field")
    }
}
