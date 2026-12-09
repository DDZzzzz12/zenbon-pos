package org.example.project.features.tse

import org.example.project.db.DatabaseEngine
import org.example.project.db.FiscalPgSchema
import org.example.project.db.postgres.PostgresEngine
import org.example.project.db.testing.EmbeddedPostgresServer

/**
 * Runs [TseExportArchiveRepositoryContract] on PostgreSQL: a fresh embedded database per test with the
 * production-shaped schema from `:fiscal-pgcheck` ([FiscalPgSchema]).
 */
class TseExportArchiveRepositoryPostgresTest : TseExportArchiveRepositoryContract() {
    override fun newEngine(): DatabaseEngine {
        val dataSource = EmbeddedPostgresServer.newDatabase()
        FiscalPgSchema.create(dataSource)
        return PostgresEngine(dataSource)
    }
}
