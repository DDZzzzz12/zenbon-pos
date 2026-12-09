package org.example.project.features.reservation

import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestEngines

/** Runs [ReservationTableAssignmentRepositoryContract] on PostgreSQL: a fresh embedded database per test with the `:ecr-pgcheck` schema. */
class ReservationTableAssignmentRepositoryPostgresTest : ReservationTableAssignmentRepositoryContract() {
    override fun newEngine(): DatabaseEngine = EcrTestEngines.postgres()
}
