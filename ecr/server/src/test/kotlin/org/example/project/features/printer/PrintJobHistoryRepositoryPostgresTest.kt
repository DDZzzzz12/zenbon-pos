package org.example.project.features.printer

import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestEngines

/** Runs [PrintJobHistoryRepositoryContract] on PostgreSQL: a fresh embedded database per test with the `:ecr-pgcheck` schema. */
class PrintJobHistoryRepositoryPostgresTest : PrintJobHistoryRepositoryContract() {
    override fun newEngine(): DatabaseEngine = EcrTestEngines.postgres()
}
