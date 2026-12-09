package org.example.project.features.salesinvoice

import org.example.project.db.AccountingPgSchema
import org.example.project.db.DatabaseEngine
import org.example.project.db.postgres.PostgresEngine
import org.example.project.db.testing.EmbeddedPostgresServer

/**
 * Runs [ArNumberSequenceConcurrencyContract] on PostgreSQL, the leg on which the issuing transactions overlap and so
 * the only one that exercises the counter row's lock and `AccountingLocks.AR_NUMBER_SEED`.
 */
class ArNumberSequenceConcurrencyPostgresTest : ArNumberSequenceConcurrencyContract() {
    override fun newEngine(): DatabaseEngine {
        val dataSource = EmbeddedPostgresServer.newDatabase()
        AccountingPgSchema.create(dataSource)
        return PostgresEngine(dataSource)
    }
}
