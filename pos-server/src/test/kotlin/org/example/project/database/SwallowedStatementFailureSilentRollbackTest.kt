package org.example.project.database

import kotlinx.coroutines.runBlocking
import org.example.project.catalog.ProductCategoryDraft
import org.example.project.catalog.ProductCategoryRepository
import org.example.project.money.Decimal
import org.example.project.testutils.seed.TestDbScope
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * **A characterisation of the PostgreSQL driver behaviour, not of a production site.** The TestDb port of the former
 * `database/bridge/PostgresAbortedCommitResidualTest` (step 5 S6 T6c), which reproduced the shape through the Exposed
 * bridge; the fact is PostgreSQL's, so it holds for `PostgresTransactor.run` as well.
 *
 * On PostgreSQL a failed statement aborts its transaction, and pgjdbc's `commit()` on an aborted transaction does not
 * fail: the server rolls back and the driver returns normally. So a block that catches a statement's `SQLException` and
 * then issues **no later statement** loses its whole transaction while `tx.run` reports success. A later statement
 * instead fails with 25P02. (The H2 suite never saw this: H2 did not abort the transaction.) The production sites that
 * once had the shape were fixed; `SilentRollbackPostgresTest` pins them. This test stays green on purpose: it documents
 * why a block must never swallow an `SQLException` inside its transaction and then finish.
 *
 * The former test's half-commit cases (a caller transaction that a migrated call joined) are retired with the bridge: a
 * `PostgresTransactor.run` never joins a caller's transaction.
 */
@Tag("testdb")
@DisplayName("Residual: on PostgreSQL a swallowed statement failure with no later statement commits nothing yet reports success")
class SwallowedStatementFailureSilentRollbackTest {
    private lateinit var db: TestDbScope

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
    }

    @AfterEach
    fun tearDown() = db.close()

    @Test
    fun `a swallowed failure with no later statement is silently rolled back while the run reports success`() {
        val outcome =
            runCatching {
                runBlocking {
                    db.engine.transactor.run(write = true) {
                        marker("RES-A")
                        swallowFailingStatement()
                    }
                }
            }

        assertTrue(outcome.isSuccess, "the run reports success: ${outcome.exceptionOrNull()}")
        assertEquals(0L, markers("RES-A"), "not even the write before the swallowed failure persisted")
    }

    @Test
    fun `a statement after the swallowed failure fails, and nothing persisted either`() {
        val outcome =
            runCatching {
                runBlocking {
                    db.engine.transactor.run(write = true) {
                        marker("RES-B")
                        swallowFailingStatement()
                        marker("RES-C")
                    }
                }
            }

        assertTrue(outcome.isFailure, "the transaction is aborted, so the next statement fails")
        assertEquals(0L, markers("RES-B"), "the write before the failure rolled back")
        assertEquals(0L, markers("RES-C"), "the write after the failure never ran")
    }

    @Test
    fun `control - the same block without the failing statement commits`() {
        runBlocking { db.engine.transactor.run(write = true) { marker("RES-OK") } }

        assertEquals(1L, markers("RES-OK"))
    }

    private fun marker(name: String) {
        db.seed
            .repository<ProductCategoryRepository>()
            .create(ProductCategoryDraft(null, name, null, null, null, true, Decimal.parse("1.00000"), "EVERYWHERE"))
    }

    /** A statement the server rejects, caught best-effort as the former production sites did. */
    private fun swallowFailingStatement() {
        try {
            db.engine.driver.execute(null, "SELECT broken_column FROM swallowed_failure_missing_table", 0)
        } catch (e: Exception) {
            // best-effort catch: "failed to ..., carry on"
        }
    }

    private fun markers(name: String): Long = db.sql.long("SELECT COUNT(*) FROM product_category WHERE name = ?", name)
}
