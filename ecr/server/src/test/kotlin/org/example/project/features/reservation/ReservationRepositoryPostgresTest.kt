package org.example.project.features.reservation

import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestEngines

/** Runs [ReservationRepositoryContract] on PostgreSQL: a fresh embedded database per test with the `:ecr-pgcheck` schema. */
class ReservationRepositoryPostgresTest : ReservationRepositoryContract() {
    override fun newEngine(): DatabaseEngine = EcrTestEngines.postgres()
}
