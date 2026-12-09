package org.example.project.audit

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.enums.setup.LogOperation
import org.example.project.core.domain.enums.websocket.ChangeEntityType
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
import kotlin.test.assertEquals

/**
 * A caller whose coroutine is already cancelled when the operation fails: the FAILED audit row and the `ERROR`
 * entry-log row must still be written (the legacy `runBlocking` writes ignored cancellation).
 *
 * Moved out of [ExceptionConverterIndependenceTest] onto TestDb in step 5 (S4l), unchanged: it needs no caller-held
 * transaction, unlike the three bridge-join tests that stay there.
 */
@Tag("testdb")
class CancelledCallerFailureRowsTest {
    private lateinit var db: TestDbScope

    @BeforeEach
    fun setup() {
        db = openAuditedScope()
    }

    @AfterEach
    fun tearDown() = db.closeAudited()

    @Test
    fun `a cancelled caller still gets its failure audit row and ERROR entry-log row`() =
        runBlocking {
            val config =
                EntryLogConfig<String>(
                    logType = ChangeEntityType.PRODUCT,
                    logOperation = LogOperation.CREATE,
                    extractLogData = { id -> EntryLogData(id, ENTRY_NAME, "unused") },
                )
            val auditor = db.operationAuditor()

            // Cancelled through the launch job itself, so the cancellation reaches the caller.
            lateinit var job: Job
            job =
                launch(start = CoroutineStart.LAZY) {
                    runCatching {
                        auditor.mutate(
                            spec =
                                AuditSpec(context = "cancelled-caller-test", operation = "CREATE_BILL", entityType = "BILL", auditEntity = { id ->
                                    AuditEntityRef(id = AUDIT_ENTITY_ID, name = "product $id")
                                }),
                            entryLog = config,
                        ) {
                            job.cancel()
                            throw IllegalStateException("boom after cancel")
                        }
                    }
                }
            job.start()
            job.join()

            assertEquals(
                1L,
                db.sql.long("SELECT COUNT(*) FROM transaction_audit_log WHERE entity_name = ?", ExceptionConverter.FAILED_ENTITY_NAME),
                "the FAILED audit row must be written although the caller is cancelled",
            )
            assertEquals(
                1L,
                db.sql.long("SELECT COUNT(*) FROM entry_log WHERE operation = ?", LogOperation.ERROR),
                "the ERROR entry-log row must be written although the caller is cancelled",
            )
        }

    private companion object {
        const val ENTRY_NAME = "Independence"
        const val AUDIT_ENTITY_ID = "independence-1"
    }
}
