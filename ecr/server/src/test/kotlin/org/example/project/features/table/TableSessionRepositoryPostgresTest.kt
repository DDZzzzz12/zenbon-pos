package org.example.project.features.table

import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestEngines

/** Runs [TableSessionRepositoryContract] on PostgreSQL: a fresh embedded database per test with the `:ecr-pgcheck` schema. */
class TableSessionRepositoryPostgresTest : TableSessionRepositoryContract() {
    override fun newEngine(): DatabaseEngine = EcrTestEngines.postgres()
}
