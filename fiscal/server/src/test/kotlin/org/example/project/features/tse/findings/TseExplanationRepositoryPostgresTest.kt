package org.example.project.features.tse.findings

import org.example.project.db.DatabaseEngine
import org.example.project.db.FiscalPgSchema
import org.example.project.db.postgres.PostgresEngine
import org.example.project.db.testing.EmbeddedPostgresServer
import org.junit.jupiter.api.Test
import java.sql.SQLException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Runs [TseExplanationRepositoryContract] on PostgreSQL: a fresh embedded database per test with the
 * production-shaped schema from `:fiscal-pgcheck` ([FiscalPgSchema]), plus the case only production's
 * engine enforces.
 */
class TseExplanationRepositoryPostgresTest : TseExplanationRepositoryContract() {
    override fun newEngine(): DatabaseEngine {
        val dataSource = EmbeddedPostgresServer.newDatabase()
        FiscalPgSchema.create(dataSource)
        return PostgresEngine(dataSource)
    }

    @Test
    fun `a second correction of one entry is refused`() {
        val first = insert(entry(text = "erst"))
        val correction = insert(entry(text = "korrigiert", supersedesId = first.id))

        assertFailsWith<SQLException> { insert(entry(text = "nochmal", supersedesId = first.id)) }
        assertEquals(listOf(first.id, correction.id), write { repository.all() }.map { it.id })
    }
}
