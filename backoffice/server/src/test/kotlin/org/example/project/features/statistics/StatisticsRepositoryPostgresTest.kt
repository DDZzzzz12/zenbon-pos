package org.example.project.features.statistics

import org.example.project.db.DatabaseEngine
import org.example.project.db.postgres.PostgresEngine
import org.example.project.db.testing.EmbeddedPostgresServer
import org.example.project.db.testing.ScratchDdl
import java.io.File

/**
 * Runs [StatisticsRepositoryContract] on PostgreSQL: a fresh embedded database per test with the production-shaped
 * ecr schema from `:ecr-pgcheck` (path from the `ecr.pgSchema` system property).
 */
class StatisticsRepositoryPostgresTest : StatisticsRepositoryContract() {
    override fun newEngine(): DatabaseEngine {
        val dataSource = EmbeddedPostgresServer.newDatabase()
        val schema = File(requireNotNull(System.getProperty("ecr.pgSchema")) { "ecr.pgSchema is not set" })
        dataSource.connection.use { it.createStatement().execute(ScratchDdl.fromSq(schema)) }
        return PostgresEngine(dataSource)
    }
}
