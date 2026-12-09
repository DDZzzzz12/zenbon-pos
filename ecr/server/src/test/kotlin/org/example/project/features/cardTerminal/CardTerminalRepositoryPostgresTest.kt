package org.example.project.features.cardTerminal

import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestEngines

/** Runs [CardTerminalRepositoryContract] on PostgreSQL: a fresh embedded database per test with the `:ecr-pgcheck` schema. */
class CardTerminalRepositoryPostgresTest : CardTerminalRepositoryContract() {
    override fun newEngine(): DatabaseEngine = EcrTestEngines.postgres()
}
