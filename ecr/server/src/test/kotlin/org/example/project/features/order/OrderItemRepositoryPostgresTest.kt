package org.example.project.features.order

import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestEngines

/** Runs [OrderItemRepositoryContract] on PostgreSQL: a fresh embedded database per test with the `:ecr-pgcheck` schema. */
class OrderItemRepositoryPostgresTest : OrderItemRepositoryContract() {
    override fun newEngine(): DatabaseEngine = EcrTestEngines.postgres()
}
