package org.example.project.features.printer

import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestEngines

/** Runs [PrinterLocationRepositoryContract] on PostgreSQL: a fresh embedded database per test with the `:ecr-pgcheck` schema. */
class PrinterLocationRepositoryPostgresTest : PrinterLocationRepositoryContract() {
    override fun newEngine(): DatabaseEngine = EcrTestEngines.postgres()
}
