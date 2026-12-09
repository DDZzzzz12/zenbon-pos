package org.example.project.features.audit

import org.example.project.db.DatabaseEngine
import org.example.project.db.postgres.PostgresEngine
import org.example.project.db.testing.EmbeddedPostgresServer
import org.example.project.db.testing.ScratchDdl
import java.io.File

/**
 * Runs [TransactionAuditRepositoryContract] on PostgreSQL: a fresh embedded database per test with the
 * production-shaped schema from `:platform-pgcheck` (path from the `platform.pgSchema` system property).
 */
class TransactionAuditRepositoryPostgresTest : TransactionAuditRepositoryContract() {
    override fun newEngine(): DatabaseEngine {
        val dataSource = EmbeddedPostgresServer.newDatabase()
        val schema = File(requireNotNull(System.getProperty("platform.pgSchema")) { "platform.pgSchema is not set" })
        dataSource.connection.use { it.createStatement().execute(ScratchDdl.fromSq(schema)) }
        return PostgresEngine(dataSource)
    }
}
