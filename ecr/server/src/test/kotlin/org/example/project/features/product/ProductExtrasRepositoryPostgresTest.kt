package org.example.project.features.product

import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestEngines

/** Runs [ProductExtrasRepositoryContract] on PostgreSQL: a fresh embedded database per test with the `:ecr-pgcheck` schema. */
class ProductExtrasRepositoryPostgresTest : ProductExtrasRepositoryContract() {
    override fun newEngine(): DatabaseEngine = EcrTestEngines.postgres()
}
