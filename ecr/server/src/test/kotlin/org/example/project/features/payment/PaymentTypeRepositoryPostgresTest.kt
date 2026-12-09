package org.example.project.features.payment

import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestEngines

/** Runs [PaymentTypeRepositoryContract] on PostgreSQL: a fresh embedded database per test with the `:ecr-pgcheck` schema. */
class PaymentTypeRepositoryPostgresTest : PaymentTypeRepositoryContract() {
    override fun newEngine(): DatabaseEngine = EcrTestEngines.postgres()
}
