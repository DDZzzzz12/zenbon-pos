package org.example.project.features.bill

import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestEngines

/** Runs [BillPromotionRepositoryContract] on PostgreSQL: a fresh embedded database per test with the `:ecr-pgcheck` schema. */
class BillPromotionRepositoryPostgresTest : BillPromotionRepositoryContract() {
    override fun newEngine(): DatabaseEngine = EcrTestEngines.postgres()

    override val sumKeepsScale = true
}
