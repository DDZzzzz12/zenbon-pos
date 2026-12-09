package org.example.project.features.cardTerminal

import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestEngines

/** Runs [CardTransactionRepositoryContract] on PostgreSQL: a fresh embedded database per test with the `:ecr-pgcheck` schema. */
class CardTransactionRepositoryPostgresTest : CardTransactionRepositoryContract() {
    override fun newEngine(): DatabaseEngine = EcrTestEngines.postgres()
}
