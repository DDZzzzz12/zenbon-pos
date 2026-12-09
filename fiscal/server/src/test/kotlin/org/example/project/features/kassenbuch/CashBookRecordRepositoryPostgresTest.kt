package org.example.project.features.kassenbuch

import org.example.project.db.DatabaseEngine
import org.example.project.db.FiscalPgSchema
import org.example.project.db.postgres.PostgresEngine
import org.example.project.db.testing.EmbeddedPostgresServer

/**
 * Runs [CashBookRecordRepositoryContract] on PostgreSQL: a fresh embedded database per test with the
 * production-shaped schema from `:fiscal-pgcheck` ([FiscalPgSchema]).
 */
class CashBookRecordRepositoryPostgresTest : CashBookRecordRepositoryContract() {
    override val oneFiscalIndexViolation = "idx_cash_book_one_fiscal_per_shop"

    override fun newEngine(): DatabaseEngine {
        val dataSource = EmbeddedPostgresServer.newDatabase()
        FiscalPgSchema.create(dataSource)
        return PostgresEngine(dataSource)
    }
}
