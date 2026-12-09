package org.example.project.features.table

import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestEngines

/** Runs [CombinableTablesRepositoryContract] on PostgreSQL: a fresh embedded database per test with the `:ecr-pgcheck` schema. */
class CombinableTablesRepositoryPostgresTest : CombinableTablesRepositoryContract() {
    override fun newEngine(): DatabaseEngine = EcrTestEngines.postgres()
}
