package org.example.project.audit

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.enums.product.ProductType
import org.example.project.core.domain.enums.setup.LogOperation
import org.example.project.core.domain.enums.websocket.ChangeEntityType
import org.example.project.features.product.domain.models.ProductChange
import org.example.project.features.product.domain.repository.ProductRepository
import org.example.project.money.Decimal
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.platform.operationAuditor
import org.example.project.testutils.seed.services.closeAudited
import org.example.project.testutils.seed.services.openAuditedScope
import org.example.project.utils.errorHandling.AuditSpec
import org.example.project.utils.errorHandling.ExceptionConverter
import org.example.project.utils.log.AuditEntityRef
import org.example.project.utils.log.EntryLogConfig
import org.example.project.utils.log.EntryLogData
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals

/**
 * What an audited mutation (`OperationAuditor.mutate`, which took over the entry-log half of `catchingThrows`) leaves
 * behind when it or its caller fails: the audit rows are written in their own transactions
 * (`Transactor.runIndependent`), so they do not depend on the mutation's outcome.
 *
 * On TestDb since step 5 (S6 T6c). The three H2 tests were written for the Exposed bridge, where a legacy caller held
 * an ambient transaction on the coroutine context that `mutate`'s `tx.run` joined and the caller could roll back
 * afterwards. That caller-held transaction no longer exists on the engines (a `PostgresTransactor.run` never joins a
 * caller's transaction, and its block cannot call a suspend function), so:
 * - "the success audit row survives the caller's rollback and the entry-log row does not" is ported as its
 *   engine-shaped twin: both rows are committed, and a caller failing after `mutate` returned takes none of them back
 *   (the entry-log row is no longer rolled back by a caller, because it is committed with the mutation, not with a
 *   caller); the entry-log row rolling back with a failed mutation is a separate test below;
 * - "a failing mutate keeps its failure rows while the insert rolls back" is ported unchanged apart from the wrapper;
 * - "`runIndependent` called from the ambient `dbQuery` coroutine commits on its own" is retired: its subject is the
 *   ambient coroutine transaction, which is gone; `runIndependent` itself is `run(write = true)` on a new thread
 *   transaction, exercised by every audit row these tests count.
 * The cancelled-caller case lives in [CancelledCallerFailureRowsTest].
 */
@Tag("testdb")
class ExceptionConverterIndependenceTest {
    private lateinit var db: TestDbScope

    @BeforeEach
    fun setup() {
        db = openAuditedScope()
    }

    @AfterEach
    fun tearDown() = db.closeAudited()

    @Test
    fun `the success audit row and the entry-log row are committed and a caller failing afterwards takes neither back`() =
        runBlocking {
            val categoryId = db.seed.category().id
            val thrown =
                assertThrows<IllegalStateException> {
                    runBlocking {
                        db.operationAuditor().mutate(spec = spec("independence-test"), entryLog = config("must stay")) {
                            insertProduct(categoryId)
                            "1"
                        }
                        throw IllegalStateException("caller fails after the mutation")
                    }
                }

            assertEquals("caller fails after the mutation", thrown.message)
            assertEquals(1L, auditRows(), "the success audit row is committed on its own")
            assertEquals(1L, entryLogRows(), "the entry-log row is committed with the mutation")
            assertEquals(1L, productRows(), "the mutation is committed")
        }

    /** The entry-log row is part of the mutation's own transaction: when it cannot be written, the insert goes with it. */
    @Test
    fun `an entry-log row that cannot be written rolls the insert back and keeps the failure rows`() =
        runBlocking {
            val categoryId = db.seed.category().id
            val failing =
                EntryLogConfig<String>(
                    logType = ChangeEntityType.PRODUCT,
                    logOperation = LogOperation.CREATE,
                    extractLogData = { error("entry-log data unavailable") },
                )

            assertThrows<IllegalStateException> {
                runBlocking {
                    db.operationAuditor().mutate(spec = spec("independence-entry-log-test"), entryLog = failing) {
                        insertProduct(categoryId)
                        "1"
                    }
                }
            }

            assertEquals(0L, productRows(), "the insert rolls back with the entry-log row")
            assertEquals(0L, auditRows(), "no success audit row is written for a failed mutation")
            assertEquals(1L, failedAuditRows(), "the FAILED audit row survives")
        }

    /** A `mutate` that throws: the FAILED audit row and the `ERROR` entry-log row are written independently, the insert is gone. */
    @Test
    fun `a failing mutate keeps its failure rows while the insert rolls back`() =
        runBlocking {
            val categoryId = db.seed.category().id

            assertThrows<IllegalStateException> {
                runBlocking {
                    db.operationAuditor().mutate(spec = spec("independence-failure-test"), entryLog = config("unused")) {
                        insertProduct(categoryId)
                        throw IllegalStateException("boom")
                    }
                }
            }

            assertEquals(1L, failedAuditRows(), "the FAILED audit row must survive the rollback")
            assertEquals(
                1L,
                db.sql.long("SELECT COUNT(*) FROM entry_log WHERE operation = ?", LogOperation.ERROR),
                "the ERROR entry-log row must survive the rollback",
            )
            assertEquals(0L, productRows(), "the insert is rolled back")
        }

    private fun spec(context: String) =
        AuditSpec<String>(context = context, operation = "CREATE_BILL", entityType = "BILL", auditEntity = { id ->
            AuditEntityRef(id = AUDIT_ENTITY_ID, name = "product $id")
        })

    private fun config(message: String) =
        EntryLogConfig<String>(
            logType = ChangeEntityType.PRODUCT,
            logOperation = LogOperation.CREATE,
            extractLogData = { id -> EntryLogData(id, ENTRY_NAME, message) },
        )

    /** Inside `mutate`'s transaction: the repository joins it. */
    private fun insertProduct(categoryId: Int) {
        db.seed.repository<ProductRepository>().create(
            ProductChange(
                productNumber = PRODUCT_NUMBER,
                name = ENTRY_NAME,
                enName = null,
                chName = null,
                description = null,
                price = Decimal.parse("1.0000"),
                categoryId = categoryId,
                productType = ProductType.FOOD,
                isActive = true,
                allowCustomPrice = false,
                imageUrl = null,
                pfandTypeId = null,
            ),
        )
    }

    private fun auditRows(): Long = db.sql.long("SELECT COUNT(*) FROM transaction_audit_log WHERE entity_id = ?", AUDIT_ENTITY_ID)

    private fun failedAuditRows(): Long = db.sql.long("SELECT COUNT(*) FROM transaction_audit_log WHERE entity_name = ?", ExceptionConverter.FAILED_ENTITY_NAME)

    private fun entryLogRows(): Long = db.sql.long("SELECT COUNT(*) FROM entry_log WHERE entity_name = ?", ENTRY_NAME)

    private fun productRows(): Long = db.sql.long("SELECT COUNT(*) FROM product WHERE product_number = ?", PRODUCT_NUMBER)

    private companion object {
        const val PRODUCT_NUMBER = "INDEPENDENT"
        const val ENTRY_NAME = "Independence"
        const val AUDIT_ENTITY_ID = "independence-1"
    }
}
