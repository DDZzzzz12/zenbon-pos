package org.example.project.features.audit

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.enums.setup.LogOperation
import org.example.project.core.domain.enums.websocket.ChangeEntityType
import org.example.project.db.DatabaseEngine
import org.example.project.db.insertEmployee
import org.example.project.features.audit.data.repository.AuditActorLookupImpl
import org.example.project.features.audit.data.repository.AuditWriteRepositoryImpl
import org.example.project.features.audit.domain.models.AuditActor
import org.example.project.features.audit.domain.models.NewEntryLog
import org.example.project.features.audit.domain.models.NewTransactionAudit
import org.example.project.features.audit.domain.repository.AuditActorLookup
import org.example.project.features.audit.domain.repository.AuditWriteRepository
import org.example.project.money.Decimal
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Behaviour [AuditWriteRepositoryImpl] and [AuditActorLookupImpl] must show on every engine. Subclasses
 * supply a fresh, empty database with the platform schema per test through [newEngine]. Rows are read
 * back and seeded with raw SQL through the engine driver, independent of the code under test.
 */
abstract class AuditWriteRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var writes: AuditWriteRepository
    private lateinit var actors: AuditActorLookup

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        writes = AuditWriteRepositoryImpl(engine)
        actors = AuditActorLookupImpl(engine)
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private val ada = UUID.fromString("6f9619ff-8b86-d011-b42d-00c04fc964ff")
    private val bob = UUID.fromString("0b6c3a52-1f2e-4f3a-9d8e-1c2b3a4d5e6f")

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun <T> read(block: () -> T): T = runBlocking { engine.transactor.run(write = false, block = block) }

    private fun seedEmployee(
        id: UUID,
        username: String,
        number: String,
        name: Pair<String, String>? = null,
    ) = write {
        insertEmployee(engine.driver, id, username, number)
        if (name != null) {
            engine.driver.execute(
                null,
                "INSERT INTO employee_info (employee_id, first_name, last_name, created_at, updated_at) " +
                    "VALUES (?, ?, ?, '2026-11-05T10:00:00.000000', '2026-11-05T10:00:00.000000')",
                3,
            ) {
                bindString(0, id.toString())
                bindString(1, name.first)
                bindString(2, name.second)
            }
            engine.driver.execute(
                null,
                "UPDATE employees SET info_id = (SELECT employee_info_id FROM employee_info WHERE employee_id = ?) WHERE employee_id = ?",
                2,
            ) {
                bindString(0, id.toString())
                bindString(1, id.toString())
            }
        }
    }

    private fun seedTerminal(
        deviceId: String,
        clientId: String,
    ) = write {
        engine.driver.execute(
            null,
            "INSERT INTO terminals (device_id, terminal_id, registered_at, last_seen_at) " +
                "VALUES (?, ?, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)",
            2,
        ) {
            bindString(0, deviceId)
            bindString(1, clientId)
        }
    }

    /** One row of [sql] as text columns (null stays null). */
    private fun row(
        sql: String,
        columns: Int,
        id: Long,
    ): List<String?> =
        read {
            val mapper = { cursor: SqlCursor ->
                check(cursor.next().value) { "no row for id $id" }
                QueryResult.Value((0 until columns).map { cursor.getString(it) })
            }
            engine.driver.executeQuery(null, sql, mapper, 1) { bindLong(0, id) }.value
        }

    private fun audit(
        transactionId: String = UUID.randomUUID().toString(),
        entityName: String? = "Bill 4711",
        amountImpact: Decimal? = null,
        fiscalRecordId: String? = null,
    ) = NewTransactionAudit(
        transactionId = transactionId,
        employeeId = ada.toString(),
        employeeNumber = "1001",
        authorizationType = "TEMPORARY_SESSION",
        authorizingManagerId = bob.toString(),
        authorizingManagerName = "Bob Manager",
        operation = "CREATE_BILL",
        entityType = "BILL",
        entityId = "4711",
        entityName = entityName,
        beforeState = "{\"before\":1}",
        afterState = "{\"after\":2}",
        changesSummary = "SUCCESS: CREATE_BILL completed successfully",
        deviceId = "client-7",
        ipAddress = "10.0.0.7",
        reason = "Success",
        amountImpact = amountImpact,
        currencyCode = "EUR",
        metadata = "{\"context\":\"test\"}",
        timestamp = "2026-11-05T10:15:30.123",
        fiscalRecordId = fiscalRecordId,
        traceId = "trace-1",
        createdAt = "2026-11-05T10:15:30.124",
    )

    @Test
    fun `an entry-log insert reads back with every field`() {
        seedEmployee(ada, "ada", "1001")
        val id =
            write {
                writes.insertEntryLog(
                    NewEntryLog(ChangeEntityType.PRODUCT, LogOperation.UPDATE, "42", "Pizza", "price changed", ada),
                )
            }

        val stored =
            row(
                "SELECT entry_log.\"type\", operation, entity_id, entity_name, message, employee_id, created_at FROM entry_log WHERE id = ?",
                7,
                id,
            )
        assertEquals(listOf("PRODUCT", "UPDATE", "42", "Pizza", "price changed", ada.toString()), stored.take(6))
        assertTrue(stored[6]!!.startsWith("20"), "created_at is stamped: ${stored[6]}")
    }

    @Test
    fun `two entry-log inserts return the ids the database generated`() {
        val first = write { writes.insertEntryLog(NewEntryLog(ChangeEntityType.PRODUCT, LogOperation.CREATE, "1", "A", null, null)) }
        val second = write { writes.insertEntryLog(NewEntryLog(ChangeEntityType.PRODUCT, LogOperation.DELETE, "1", "A", null, null)) }

        assertNotEquals(first, second)
        assertEquals(listOf("CREATE", null, null), row("SELECT operation, message, employee_id FROM entry_log WHERE id = ?", 3, first))
        assertEquals(listOf("DELETE"), row("SELECT operation FROM entry_log WHERE id = ?", 1, second))
    }

    @Test
    fun `an overlong entry-log name and message are clipped to 50 and 500 chars`() {
        val id =
            write {
                writes.insertEntryLog(
                    NewEntryLog(ChangeEntityType.CATEGORY, LogOperation.CREATE, "7", "n".repeat(60), "m".repeat(600), null),
                )
            }

        val (name, message) = row("SELECT entity_name, message FROM entry_log WHERE id = ?", 2, id)
        assertEquals("n".repeat(50), name)
        assertEquals("m".repeat(500), message)
    }

    @Test
    fun `an audit insert reads back with every field`() {
        val row = audit(transactionId = "tx-1", amountImpact = Decimal.parse("-3"), fiscalRecordId = "fiscal-9")
        val id = write { writes.insertTransactionAudit(row) }

        val stored =
            row(
                "SELECT transaction_id, employee_id, employee_number, authorization_type, authorizing_manager_id, " +
                    "authorizing_manager_name, operation, entity_type, entity_id, entity_name, before_state, after_state, " +
                    "changes_summary, device_id, ip_address, reason, amount_impact, currency_code, metadata, " +
                    "transaction_audit_log.\"timestamp\", fiscal_record_id, trace_id, created_at " +
                    "FROM transaction_audit_log WHERE id = ?",
                23,
                id,
            )
        val expected =
            listOf(
                "tx-1",
                ada.toString(),
                "1001",
                "TEMPORARY_SESSION",
                bob.toString(),
                "Bob Manager",
                "CREATE_BILL",
                "BILL",
                "4711",
                "Bill 4711",
                "{\"before\":1}",
                "{\"after\":2}",
                "SUCCESS: CREATE_BILL completed successfully",
                "client-7",
                "10.0.0.7",
                "Success",
                "-3.00",
                "EUR",
                "{\"context\":\"test\"}",
                "2026-11-05T10:15:30.123",
                "fiscal-9",
                "trace-1",
                "2026-11-05T10:15:30.124",
            )
        assertEquals(expected, stored)
    }

    @Test
    fun `an overlong audit entity name is clipped to 255 chars and the amount keeps two decimals`() {
        val id = write { writes.insertTransactionAudit(audit(entityName = "e".repeat(300), amountImpact = Decimal.parse("12.5"))) }

        val (name, amount) = row("SELECT entity_name, amount_impact FROM transaction_audit_log WHERE id = ?", 2, id)
        assertEquals("e".repeat(255), name)
        assertEquals("12.50", amount)
    }

    @Test
    fun `an overlong fiscal record id is clipped to 100 chars and null columns stay null`() {
        val nulls = audit(entityName = null, fiscalRecordId = "f".repeat(150)).copy(authorizingManagerId = null, traceId = null)
        val id = write { writes.insertTransactionAudit(nulls) }

        val (fiscal, name, amount, manager, trace) =
            row(
                "SELECT fiscal_record_id, entity_name, amount_impact, authorizing_manager_id, trace_id FROM transaction_audit_log WHERE id = ?",
                5,
                id,
            )
        assertEquals("f".repeat(100), fiscal)
        assertNull(name)
        assertNull(amount)
        assertNull(manager)
        assertNull(trace)
    }

    @Test
    fun `employeeByIdOrNumber finds an employee by id and by number with the personnel name`() {
        seedEmployee(ada, "ada", "1001", name = "Ada" to "Lovelace")
        val expected = AuditActor(ada, "1001", "Ada Lovelace")

        assertEquals(expected, read { actors.employeeByIdOrNumber(ada.toString()) })
        assertEquals(expected, read { actors.employeeByIdOrNumber("1001") })
    }

    @Test
    fun `employeeByIdOrNumber falls back to the username without a personnel record`() {
        seedEmployee(bob, "bob.builder", "1002")

        assertEquals(AuditActor(bob, "1002", "bob.builder"), read { actors.employeeByIdOrNumber(bob.toString()) })
        assertEquals(AuditActor(bob, "1002", "bob.builder"), read { actors.employeeByIdOrNumber("1002") })
    }

    @Test
    fun `employeeByIdOrNumber returns null for an unknown id or number`() {
        seedEmployee(ada, "ada", "1001")

        assertNull(read { actors.employeeByIdOrNumber(UUID.randomUUID().toString()) })
        assertNull(read { actors.employeeByIdOrNumber("9999") })
        assertNull(read { actors.employeeByIdOrNumber("") })
    }

    @Test
    fun `terminalClientIdForDevice returns the paired terminal's client id`() {
        seedTerminal("dev-1", "client-1")
        seedTerminal("dev-2", "client-2")

        assertEquals("client-1", read { actors.terminalClientIdForDevice("dev-1") })
        assertNull(read { actors.terminalClientIdForDevice("dev-unknown") })
    }
}
