package org.example.project.features.tse

import org.example.project.db.DatabaseEngine
import org.example.project.db.FiscalPgSchema
import org.example.project.db.postgres.PostgresEngine
import org.example.project.db.testing.EmbeddedPostgresServer
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails

/**
 * Runs [TseTransactionRepositoryContract] on PostgreSQL: a fresh embedded database per test with the
 * production-shaped schema from `:fiscal-pgcheck` ([FiscalPgSchema]).
 */
class TseTransactionRepositoryPostgresTest : TseTransactionRepositoryContract() {
    override fun newEngine(): DatabaseEngine {
        val dataSource = EmbeddedPostgresServer.newDatabase()
        FiscalPgSchema.create(dataSource)
        return PostgresEngine(dataSource)
    }

    /**
     * A fresh install's partial unique index. Upgraded installs may carry it non-unique, which is why the signer
     * resolves two live rows by adoption (newest first) and never relies on this refusal.
     */
    @Test
    fun `a second live row for one Vorgang is refused by the partial index`() {
        inTransaction { repository.insert(newTransaction(transactionNumber = 100)) }

        assertFails { inTransaction { repository.insert(newTransaction(transactionNumber = 101)) } }
        assertEquals(100L, inTransaction { repository.findCurrentByReference("79", "BILL") }?.transactionNumber)
    }
}
