package org.example.project.features.order

import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestEngines

/** Runs [OrderRepositoryContract] on PostgreSQL: a fresh embedded database per test with the `:ecr-pgcheck` schema. */
class OrderRepositoryPostgresTest : OrderRepositoryContract() {
    override fun newEngine(): DatabaseEngine = EcrTestEngines.postgres()
}
