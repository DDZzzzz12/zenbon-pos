package org.example.project.features.customexport

import org.example.project.db.DatabaseEngine
import org.example.project.db.postgres.PostgresEngine
import org.example.project.db.testing.EmbeddedPostgresServer
import org.example.project.db.testing.ScratchDdl
import java.io.File

/**
 * Runs [ExportDefinitionRepositoryContract] on PostgreSQL: a fresh embedded database per test with the
 * production-shaped schema from `:backoffice-pgcheck` (path from the `backoffice.pgSchema` system property).
 */
class ExportDefinitionRepositoryPostgresTest : ExportDefinitionRepositoryContract() {
    override fun newEngine(): DatabaseEngine {
        val dataSource = EmbeddedPostgresServer.newDatabase()
        val schema = File(requireNotNull(System.getProperty("backoffice.pgSchema")) { "backoffice.pgSchema is not set" })
        dataSource.connection.use { it.createStatement().execute(ScratchDdl.fromSq(schema)) }
        return PostgresEngine(dataSource)
    }
}
