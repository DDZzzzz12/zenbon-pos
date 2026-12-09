package org.example.project.features.audit

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.example.project.core.domain.enums.setup.LogOperation
import org.example.project.core.domain.enums.websocket.ChangeEntityType
import org.example.project.db.DatabaseEngine
import org.example.project.features.audit.data.repository.AuditActorLookupImpl
import org.example.project.features.audit.data.repository.AuditWriteRepositoryImpl
import org.example.project.features.auth.data.ApprovalAuthorization
import org.example.project.utils.errorHandling.AuditSpec
import org.example.project.utils.errorHandling.ExceptionConverter
import org.example.project.utils.errorHandling.OperationAuditor
import org.example.project.utils.log.AuditEntityRef
import org.example.project.utils.log.EntryLogConfig
import org.example.project.utils.log.EntryLogData
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.MDC
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Behaviour [OperationAuditor] must show on every engine. Subclasses supply a fresh, empty database with
 * the platform schema per test through [newEngine]. The mutation under test inserts a `terminals` row;
 * rows are read back with raw SQL through the engine driver, independent of the code under test.
 */
abstract class OperationAuditorContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var auditor: OperationAuditor

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        auditor = OperationAuditor(engine.transactor, AuditWriteRepositoryImpl(engine), AuditActorLookupImpl(engine))
    }

    @AfterEach
    fun closeEngine() {
        MDC.remove("traceId")
        engine.close()
        afterEngineClosed()
    }

    private val billSpec =
        AuditSpec<String>(
            context = "contract",
            operation = "CREATE_BILL",
            entityType = "BILL",
            auditEntity = { id -> AuditEntityRef(id = id, name = "Bill $id") },
            auditState = { id -> "{\"id\":\"$id\"}" },
        )

    private val terminalLog =
        EntryLogConfig<String>(
            logType = ChangeEntityType.TERMINAL,
            logOperation = LogOperation.CREATE,
            extractLogData = { device -> EntryLogData(device, "terminal $device") },
        )

    @Test
    fun `audited success writes one success row with the named entity, the rendered state and the trace id`() {
        MDC.put("traceId", "trace-ok")

        val value = runBlocking { auditor.audited(billSpec) { "4711" } }

        assertEquals("4711", value)
        assertEquals(
            listOf(listOf("4711", "Bill 4711", "{\"id\":\"4711\"}", "trace-ok", "Success", "DIRECT")),
            auditRows("entity_id, entity_name, after_state, trace_id, reason, authorization_type", 6),
        )
    }

    @Test
    fun `audited failure writes one failure row, runs undo once and rethrows the same exception`() {
        var undone = 0
        val boom = IllegalStateException("boom")

        val thrown =
            assertThrows<IllegalStateException> {
                runBlocking { auditor.audited(billSpec.copy(failedEntityId = "4711"), undo = { undone++ }) { throw boom } }
            }

        assertSame(boom, thrown)
        assertEquals(1, undone)
        assertEquals(
            listOf(listOf("4711", ExceptionConverter.FAILED_ENTITY_NAME, "ERROR: IllegalStateException: boom")),
            auditRows("entity_id, entity_name, reason", 3),
        )
    }

    @Test
    fun `mutate success commits the mutation and its entry-log row together`() {
        val value = runBlocking { auditor.mutate(billSpec, terminalLog) { insertTerminal("dev-ok") } }

        assertEquals("dev-ok", value)
        assertEquals(1L, count("SELECT COUNT(*) FROM terminals WHERE device_id = 'dev-ok'"))
        assertEquals(listOf(listOf("TERMINAL", "CREATE", "dev-ok", "terminal dev-ok")), entryLogRows())
        assertEquals(listOf(listOf("dev-ok", "Success")), auditRows("entity_id, reason", 2))
    }

    /** Review Focus 1: the failure rows are written after the rollback, without meeting the writer. */
    @Test
    fun `mutate failure rolls back the mutation and writes the ERROR entry-log row and the failure row`() {
        var undone = 0
        val boom = IllegalStateException("boom")

        val thrown =
            assertTimeoutPreemptively<IllegalStateException>(Duration.ofSeconds(5)) {
                assertThrows<IllegalStateException> {
                    runBlocking {
                        auditor.mutate(billSpec.copy(context = "mutate(deviceId=dev-bad)"), terminalLog, undo = { undone++ }) {
                            insertTerminal("dev-bad")
                            throw boom
                        }
                    }
                }
            }

        // The original, or kotlinx.coroutines' stack-trace-recovery copy of it (on with -ea), which wraps it as
        // its cause: the exception crosses the transactor's dispatcher switch.
        assertTrue(thrown === boom || thrown.cause === boom, "expected the block's exception, got $thrown")
        assertEquals(1, undone)
        assertEquals(0L, count("SELECT COUNT(*) FROM terminals WHERE device_id = 'dev-bad'"))
        assertEquals(
            listOf(listOf("TERMINAL", "ERROR", "dev-bad", "FAILED CREATE")),
            entryLogRows(),
        )
        assertEquals(listOf(listOf("FAILED", ExceptionConverter.FAILED_ENTITY_NAME)), auditRows("entity_id, entity_name", 2))
    }

    @Test
    fun `a throwing auditEntity degrades the row to UNKNOWN instead of losing it`() {
        val spec = billSpec.copy(auditEntity = { error("cannot name") })

        runBlocking { auditor.audited(spec) { "4711" } }

        assertEquals(listOf(listOf("UNKNOWN", "Successful operation")), auditRows("entity_id, entity_name", 2))
    }

    @Test
    fun `an operation outside the whitelist writes no audit row, on success or on failure`() {
        val spec = billSpec.copy(operation = "READ_BILL")

        runBlocking { auditor.audited(spec) { "4711" } }
        assertThrows<IllegalStateException> { runBlocking { auditor.audited(spec) { error("boom") } } }

        assertEquals(0L, count("SELECT COUNT(*) FROM transaction_audit_log"))
    }

    @Test
    fun `an approval in the caller's coroutine context is stamped on the row`() {
        val approval = ApprovalAuthorization(requestId = "req-1", managerId = "mgr-1", managerName = "Mia Manager")

        runBlocking { withContext(approval) { auditor.audited(billSpec) { "4711" } } }

        assertEquals(
            listOf(listOf("APPROVAL_REQUEST", "mgr-1", "Mia Manager")),
            auditRows("authorization_type, authorizing_manager_id, authorizing_manager_name", 3),
        )
    }

    private fun insertTerminal(deviceId: String): String {
        engine.driver.execute(
            null,
            "INSERT INTO terminals (device_id, terminal_id, registered_at, last_seen_at) " +
                "VALUES (?, ?, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)",
            2,
        ) {
            bindString(0, deviceId)
            bindString(1, "client-$deviceId")
        }
        return deviceId
    }

    private fun auditRows(
        columns: String,
        width: Int,
    ): List<List<String?>> = rows("SELECT $columns FROM transaction_audit_log ORDER BY id", width)

    private fun entryLogRows(): List<List<String?>> = rows("SELECT type, operation, entity_id, entity_name FROM entry_log ORDER BY id", 4)

    private fun rows(
        sql: String,
        width: Int,
    ): List<List<String?>> =
        runBlocking {
            engine.transactor.run {
                val mapper = { cursor: SqlCursor ->
                    val out = mutableListOf<List<String?>>()
                    while (cursor.next().value) out += (0 until width).map { cursor.getString(it) }
                    QueryResult.Value(out.toList())
                }
                engine.driver.executeQuery(null, sql, mapper, 0).value
            }
        }

    private fun count(sql: String): Long =
        runBlocking {
            engine.transactor.run {
                val mapper = { cursor: SqlCursor ->
                    cursor.next()
                    QueryResult.Value(requireNotNull(cursor.getLong(0)))
                }
                engine.driver.executeQuery(null, sql, mapper, 0).value
            }
        }
}
