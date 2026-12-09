package org.example.project.features.voucher

import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestEngines

/** Runs [VoucherNumberAllocatorContract] on PostgreSQL: a fresh embedded database per test with the `:ecr-pgcheck` schema. */
class VoucherNumberAllocatorPostgresTest : VoucherNumberAllocatorContract() {
    override fun newEngine(): DatabaseEngine = EcrTestEngines.postgres()
}
