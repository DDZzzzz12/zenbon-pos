package org.example.project.features.order

import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestEngines

/**
 * Runs [OrderNumberAllocatorContract] on PostgreSQL: a fresh embedded database per test with the `:ecr-pgcheck`
 * schema. The only leg on which two writers are open at once, so the only one that exercises the counter's row
 * lock and `EcrLocks.ORDER_NUMBER_SEED`.
 */
class OrderNumberAllocatorPostgresTest : OrderNumberAllocatorContract() {
    override val writersOverlap = true

    override fun newEngine(): DatabaseEngine = EcrTestEngines.postgres()
}
