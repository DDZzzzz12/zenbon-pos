package org.example.project.features.document

import org.example.project.db.AccountingPgSchema
import org.example.project.db.DatabaseEngine
import org.example.project.db.postgres.PostgresEngine
import org.example.project.db.testing.EmbeddedPostgresServer

/**
 * Runs [BankStatementRecordRepositoryContract] on PostgreSQL: a fresh embedded database per test with the
 * production-shaped schema from `:accounting-pgcheck` (path from the `accounting.pgSchema` system property)
 * plus the two statement self foreign keys, whose ON DELETE SET NULL the contract relies on.
 */
class BankStatementRecordRepositoryPostgresTest : BankStatementRecordRepositoryContract() {
    override fun newEngine(): DatabaseEngine {
        val dataSource = EmbeddedPostgresServer.newDatabase()
        AccountingPgSchema.create(dataSource)
        return PostgresEngine(dataSource)
    }
}
