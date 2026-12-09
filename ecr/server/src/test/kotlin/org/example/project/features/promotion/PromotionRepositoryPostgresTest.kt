package org.example.project.features.promotion

import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestEngines

/** Runs [PromotionRepositoryContract] on PostgreSQL: a fresh embedded database per test with the `:ecr-pgcheck` schema. */
class PromotionRepositoryPostgresTest : PromotionRepositoryContract() {
    override fun newEngine(): DatabaseEngine = EcrTestEngines.postgres()
}
