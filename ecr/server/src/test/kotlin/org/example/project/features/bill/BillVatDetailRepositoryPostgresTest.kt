package org.example.project.features.bill

import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestEngines

/** Runs [BillVatDetailRepositoryContract] on PostgreSQL: a fresh embedded database per test with the `:ecr-pgcheck` schema. */
class BillVatDetailRepositoryPostgresTest : BillVatDetailRepositoryContract() {
    override fun newEngine(): DatabaseEngine = EcrTestEngines.postgres()
}
