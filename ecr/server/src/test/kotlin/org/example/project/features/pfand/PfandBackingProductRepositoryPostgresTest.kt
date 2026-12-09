package org.example.project.features.pfand

import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestEngines

/** Runs [PfandBackingProductRepositoryContract] on PostgreSQL: a fresh embedded database per test with the `:ecr-pgcheck` schema. */
class PfandBackingProductRepositoryPostgresTest : PfandBackingProductRepositoryContract() {
    override fun newEngine(): DatabaseEngine = EcrTestEngines.postgres()
}
