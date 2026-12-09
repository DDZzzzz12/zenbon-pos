package org.example.project.features.setup

import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestEngines

/** Runs [VatRepositoryContract] on PostgreSQL: a fresh embedded database per test with the `:ecr-pgcheck` schema. */
class VatRepositoryPostgresTest : VatRepositoryContract() {
    override fun newEngine(): DatabaseEngine = EcrTestEngines.postgres()
}
