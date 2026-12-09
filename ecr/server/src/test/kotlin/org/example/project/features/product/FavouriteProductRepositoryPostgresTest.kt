package org.example.project.features.product

import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestEngines

/** Runs [FavouriteProductRepositoryContract] on PostgreSQL: a fresh embedded database per test with the `:ecr-pgcheck` schema. */
class FavouriteProductRepositoryPostgresTest : FavouriteProductRepositoryContract() {
    override fun newEngine(): DatabaseEngine = EcrTestEngines.postgres()
}
