package org.example.project.features.product

import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestEngines

/** Runs [ChoiceGroupRepositoryContract] on PostgreSQL: a fresh embedded database per test with the `:ecr-pgcheck` schema. */
class ChoiceGroupRepositoryPostgresTest : ChoiceGroupRepositoryContract() {
    override fun newEngine(): DatabaseEngine = EcrTestEngines.postgres()
}
