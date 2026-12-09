package org.example.project.features.bill

import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestEngines

/**
 * Runs [BillNumberAllocatorContract] on PostgreSQL: a fresh embedded database per test with the `:ecr-pgcheck`
 * schema. The only leg on which two writers are open at once, so the only one that exercises the month row's lock
 * and `EcrLocks.BILL_NUMBER_SEED`.
 */
class BillNumberAllocatorPostgresTest : BillNumberAllocatorContract() {
    override val writersOverlap = true

    override fun newEngine(): DatabaseEngine = EcrTestEngines.postgres()
}
