package org.example.project.features.customexport

import org.example.project.db.DatabaseEngine
import org.example.project.db.postgres.PostgresEngine

/**
 * Runs [ExportResidualParityContract] on PostgreSQL, over the production schema [ExportRunnerContract]
 * builds once per test JVM, with the three compared tables emptied before each test. Foreign keys are not
 * enforced, as in [ExportRunnerPostgresTest]: the fixture names only the rows the comparison reads.
 */
class ExportResidualParityPostgresTest : ExportResidualParityContract() {
    override fun newEngine(): DatabaseEngine {
        val dataSource = ExportRunnerContract.productionDataSource
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.execute(
                    "DO $$ BEGIN EXECUTE format('ALTER DATABASE %I SET session_replication_role = replica', current_database()); END $$",
                )
                statement.execute("TRUNCATE \"invoice\", \"invoice_booking\", \"sales_invoice\" CASCADE")
            }
        }
        return PostgresEngine(dataSource)
    }
}
