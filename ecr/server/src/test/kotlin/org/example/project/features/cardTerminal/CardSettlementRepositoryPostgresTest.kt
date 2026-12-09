package org.example.project.features.cardTerminal

import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestEngines

/** Runs [CardSettlementRepositoryContract] on PostgreSQL: a fresh embedded database per test with the `:ecr-pgcheck` schema. */
class CardSettlementRepositoryPostgresTest : CardSettlementRepositoryContract() {
    override fun newEngine(): DatabaseEngine = EcrTestEngines.postgres()
}
