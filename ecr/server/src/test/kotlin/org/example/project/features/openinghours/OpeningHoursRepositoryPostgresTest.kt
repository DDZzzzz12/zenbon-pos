package org.example.project.features.openinghours

import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestEngines

/** Runs [OpeningHoursRepositoryContract] on PostgreSQL: a fresh embedded database per test with the `:ecr-pgcheck` schema. */
class OpeningHoursRepositoryPostgresTest : OpeningHoursRepositoryContract() {
    override fun newEngine(): DatabaseEngine = EcrTestEngines.postgres()
}
