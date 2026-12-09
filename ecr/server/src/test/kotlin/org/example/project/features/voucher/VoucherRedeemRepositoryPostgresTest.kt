package org.example.project.features.voucher

import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestEngines

/** Runs [VoucherRedeemRepositoryContract] on PostgreSQL: a fresh embedded database per test with the `:ecr-pgcheck` schema. */
class VoucherRedeemRepositoryPostgresTest : VoucherRedeemRepositoryContract() {
    override fun newEngine(): DatabaseEngine = EcrTestEngines.postgres()
}
