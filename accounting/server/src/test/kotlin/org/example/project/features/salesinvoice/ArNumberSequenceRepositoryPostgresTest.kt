package org.example.project.features.salesinvoice

import org.example.project.db.AccountingPgSchema
import org.example.project.db.DatabaseEngine
import org.example.project.db.postgres.PostgresEngine
import org.example.project.db.testing.EmbeddedPostgresServer

/**
 * Runs [ArNumberSequenceRepositoryContract] on PostgreSQL: a fresh embedded database per test with the
 * production-shaped schema from `:accounting-pgcheck` (path from the `accounting.pgSchema` system property).
 */
class ArNumberSequenceRepositoryPostgresTest : ArNumberSequenceRepositoryContract() {
    override fun newEngine(): DatabaseEngine {
        val dataSource = EmbeddedPostgresServer.newDatabase()
        AccountingPgSchema.create(dataSource)
        return PostgresEngine(dataSource)
    }
}
