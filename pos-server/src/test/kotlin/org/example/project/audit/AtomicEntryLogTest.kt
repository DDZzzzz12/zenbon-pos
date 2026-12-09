package org.example.project.audit

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.enums.setup.LogOperation
import org.example.project.core.domain.enums.websocket.ChangeEntityType
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.platform.operationAuditor
import org.example.project.testutils.seed.services.closeAudited
import org.example.project.testutils.seed.services.insertProductInTransaction
import org.example.project.testutils.seed.services.openAuditedScope
import org.example.project.testutils.seed.services.productCount
import org.example.project.utils.errorHandling.AuditSpec
import org.example.project.utils.errorHandling.ExceptionConverter
import org.example.project.utils.log.EntryLogConfig
import org.example.project.utils.log.EntryLogData
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertTrue

/**
 * Verifies that [ExceptionConverter.recordCrudLog] writes the entry_log row in
 * the CALLER's transaction, so a CRUD log is atomic with the mutation: it
 * survives only if the mutation commits, and is rolled back if it does not. On TestDb: the caller's transaction
 * is the engine transactor's, the mutation a product insert through the production repository.
 */
@Tag("testdb")
class AtomicEntryLogTest {
    private lateinit var db: TestDbScope

    @BeforeEach
    fun setup() {
        db = openAuditedScope()
    }

    @AfterEach
    fun tearDown() = db.closeAudited()

    private fun countEntryLogRows(): Long = db.sql.long("SELECT COUNT(*) FROM entry_log")

    private fun countRows(
        type: ChangeEntityType,
        operation: LogOperation,
    ): Long = db.sql.long("SELECT COUNT(*) FROM entry_log WHERE type = ? AND operation = ?", type, operation)

    @Test
    fun `crud log is rolled back when the mutation transaction throws`() =
        runBlocking {
            val category = db.seed.category()
            val before = countEntryLogRows()

            val thrown =
                runCatching {
                    db.engine.transactor.run(write = true) {
                        val productId = db.insertProductInTransaction(category.id, "ATOMIC_FAIL", "Atomic Fail")
                        ExceptionConverter.recordCrudLog(
                            type = ChangeEntityType.PRODUCT,
                            operation = LogOperation.CREATE,
                            entityId = productId.toString(),
                            entityName = "Atomic Fail",
                        )
                        throw IllegalStateException("boom — force rollback")
                    }
                }

            assertTrue(thrown.isFailure, "block should have thrown")
            // It failed for the stated reason (not an insert error), and the mutation itself rolled back with it.
            assertEquals("boom — force rollback", thrown.exceptionOrNull()?.message)
            assertEquals(0L, db.productCount("ATOMIC_FAIL"), "the product insert must roll back too")
            assertEquals(before, countEntryLogRows(), "entry_log row must be rolled back with the mutation")
        }

    @Test
    fun `crud log is committed exactly once when the mutation transaction succeeds`() =
        runBlocking {
            val category = db.seed.category()
            val before = countEntryLogRows()

            db.engine.transactor.run(write = true) {
                val productId = db.insertProductInTransaction(category.id, "ATOMIC_OK", "Atomic Ok")
                ExceptionConverter.recordCrudLog(
                    type = ChangeEntityType.PRODUCT,
                    operation = LogOperation.CREATE,
                    entityId = productId.toString(),
                    entityName = "Atomic Ok",
                )
            }

            assertEquals(before + 1, countEntryLogRows(), "exactly one entry_log row must be committed")
            assertEquals(1L, db.productCount("ATOMIC_OK"), "the mutation commits with its entry-log row")
        }

    @Test
    fun `mutate rolls back the entry_log when its block throws`() =
        runBlocking {
            val category = db.seed.category()
            val before = countEntryLogRows()

            // The production path (ProductCategoryServiceImpl): mutate runs the mutation and its change-feed
            // row in one write transaction; a throw inside the block must roll back the mutation AND the
            // SUCCESS-path change-feed (PRODUCT/CREATE) row. The failure path then writes one best-effort
            // ERROR row in its OWN separate transaction (by design — error logging is non-blocking), so the
            // total count rises by exactly that one ERROR row, never by a committed CREATE row.
            val thrown =
                runCatching {
                    db.operationAuditor().mutate(
                        spec = AuditSpec(context = "test(mutate rollback)"),
                        entryLog =
                            EntryLogConfig<Unit>(
                                logType = ChangeEntityType.PRODUCT,
                                logOperation = LogOperation.CREATE,
                                extractLogData = { EntryLogData("nope", "Should Not Commit", "should be rolled back") },
                            ),
                    ) {
                        run {
                            db.insertProductInTransaction(category.id, "CT_FAIL", "Catching Fail")
                            throw IllegalStateException("boom — force rollback")
                        }
                    }
                }

            assertTrue(thrown.isFailure, "mutate should have propagated the exception")
            assertEquals("boom — force rollback", thrown.exceptionOrNull()?.message, "it failed for the stated reason")
            assertEquals(0L, db.productCount("CT_FAIL"), "the product insert must roll back with the block")
            // The success-path CREATE change-feed row must NOT survive (rolled back with the mutation).
            assertEquals(
                0L,
                countRows(ChangeEntityType.PRODUCT, LogOperation.CREATE),
                "the PRODUCT/CREATE change-feed row must be rolled back when the block throws",
            )
            // Exactly one row was added overall — the intentional best-effort ERROR row from the catch path.
            assertEquals(before + 1, countEntryLogRows(), "only the best-effort ERROR row should be added")
            assertEquals(
                1L,
                countRows(ChangeEntityType.PRODUCT, LogOperation.ERROR),
                "the catch path writes one ERROR row in its own transaction",
            )
        }

    @Test
    fun `mutate commits exactly one entry_log row when the block succeeds`() =
        runBlocking {
            val category = db.seed.category()
            val before = countEntryLogRows()

            db.operationAuditor().mutate(
                spec = AuditSpec(context = "test(mutate success)"),
                entryLog =
                    EntryLogConfig<Long>(
                        logType = ChangeEntityType.PRODUCT,
                        logOperation = LogOperation.CREATE,
                        extractLogData = { productId -> EntryLogData(productId.toString(), "Catching Ok", "created") },
                    ),
            ) {
                run {
                    val productId = db.insertProductInTransaction(category.id, "CT_OK", "Catching Ok")
                    productId
                }
            }

            assertEquals(before + 1, countEntryLogRows(), "exactly one entry_log row must be committed via mutate")
            assertEquals(1L, db.productCount("CT_OK"), "the mutation commits with its entry-log row")
        }
}
