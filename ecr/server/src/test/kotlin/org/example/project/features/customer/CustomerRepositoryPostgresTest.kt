package org.example.project.features.customer

import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestEngines

/** Runs [CustomerRepositoryContract] on PostgreSQL: a fresh embedded database per test with the `:ecr-pgcheck` schema. */
class CustomerRepositoryPostgresTest : CustomerRepositoryContract() {
    override fun newEngine(): DatabaseEngine = EcrTestEngines.postgres()
}
