package org.example.project.features.order

import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestEngines

/**
 * Runs [ItemTransferRepositoryContract] on PostgreSQL: a fresh embedded database per test with the
 * `:ecr-pgcheck` schema. `order_item_ids` is `jsonb` here, so the list is also seeded as a `jsonb` literal,
 * which Postgres reads back spaced (`[3, 1, 2]`).
 */
class ItemTransferRepositoryPostgresTest : ItemTransferRepositoryContract() {
    override fun newEngine(): DatabaseEngine = EcrTestEngines.postgres()

    override val jsonLiterals: List<String> = listOf("'[3, 1, 2]'::jsonb")
}
