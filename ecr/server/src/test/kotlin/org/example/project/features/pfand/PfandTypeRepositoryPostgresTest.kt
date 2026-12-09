package org.example.project.features.pfand

import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestEngines

/** Runs [PfandTypeRepositoryContract] on PostgreSQL: a fresh embedded database per test with the `:ecr-pgcheck` schema. */
class PfandTypeRepositoryPostgresTest : PfandTypeRepositoryContract() {
    override fun newEngine(): DatabaseEngine = EcrTestEngines.postgres()
}
