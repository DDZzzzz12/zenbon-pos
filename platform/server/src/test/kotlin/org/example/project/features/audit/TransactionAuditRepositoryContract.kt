package org.example.project.features.audit

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.audit.TransactionAuditDto
import org.example.project.db.DatabaseEngine
import org.example.project.features.audit.data.repository.AuditWriteRepositoryImpl
import org.example.project.features.audit.data.repository.TransactionAuditRepositoryImpl
import org.example.project.features.audit.domain.models.NewTransactionAudit
import org.example.project.features.audit.domain.repository.TransactionAuditRepository
import org.example.project.money.Decimal
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Behaviour [TransactionAuditRepositoryImpl] must show on every engine. Subclasses supply a fresh, empty
 * database with the platform schema per test through [newEngine]. Rows are seeded through the write
 * repository (explicit timestamps), so the amount adapter round trip is covered as well.
 */
abstract class TransactionAuditRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    private lateinit var engine: DatabaseEngine
    private lateinit var repository: TransactionAuditRepository
    private lateinit var writes: AuditWriteRepositoryImpl

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = TransactionAuditRepositoryImpl(engine)
        writes = AuditWriteRepositoryImpl(engine)
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun <T> read(block: () -> T): T = runBlocking { engine.transactor.run(write = false, block = block) }

    @Suppress("LongParameterList")
    private fun seed(
        transactionId: String,
        employeeId: String = "emp-1",
        employeeNumber: String = "1001",
        authorizationType: String = "DIRECT",
        managerId: String? = null,
        operation: String = "CREATE_ORDER",
        entityType: String = "ORDER",
        entityId: String = "e-1",
        entityName: String? = null,
        reason: String? = null,
        changesSummary: String? = null,
        amount: String? = null,
        timestamp: String = "2026-06-01T10:00:00",
    ) = write {
        writes.insertTransactionAudit(
            NewTransactionAudit(
                transactionId = transactionId,
                employeeId = employeeId,
                employeeNumber = employeeNumber,
                authorizationType = authorizationType,
                authorizingManagerId = managerId,
                authorizingManagerName = null,
                operation = operation,
                entityType = entityType,
                entityId = entityId,
                entityName = entityName,
                beforeState = null,
                afterState = null,
                changesSummary = changesSummary,
                deviceId = null,
                ipAddress = null,
                reason = reason,
                amountImpact = amount?.let(Decimal::parse),
                currencyCode = "EUR",
                metadata = null,
                timestamp = timestamp,
                fiscalRecordId = null,
                traceId = null,
                createdAt = timestamp,
            ),
        )
    }

    private fun paged(query: TransactionAuditDto.PaginatedTransactionAuditQueryDto) = read { repository.findPaginated(query) }

    private fun txIds(query: TransactionAuditDto.PaginatedTransactionAuditQueryDto) = paged(query).second.map { it.transactionId }

    private fun pq(block: TransactionAuditDto.PaginatedTransactionAuditQueryDto.() -> TransactionAuditDto.PaginatedTransactionAuditQueryDto) =
        TransactionAuditDto.PaginatedTransactionAuditQueryDto().block()

    private fun seedMixed() {
        seed(
            "t-1",
            employeeId = "e1",
            employeeNumber = "1001",
            operation = "CREATE_ORDER",
            entityType = "ORDER",
            entityId = "o-1",
            entityName = "Cappuccino Order",
            timestamp = "2026-06-01T10:00:00",
        )
        seed(
            "t-2",
            employeeId = "e2",
            employeeNumber = "1002",
            operation = "VOID_BILL",
            entityType = "BILL",
            entityId = "b-1",
            entityName = "Espresso Bill",
            authorizationType = "TEMPORARY_SESSION",
            managerId = "m-1",
            timestamp = "2026-06-02T10:00:00",
        )
        seed(
            "t-3",
            employeeId = "e1",
            employeeNumber = "1001",
            operation = "VOID_BILL",
            entityType = "BILL",
            entityId = "b-2",
            entityName = null,
            timestamp = "2026-06-03T10:00:00",
        )
    }

    @Test
    fun `findByTransactionId returns the record or null`() {
        seed("t-1", amount = "12.50", entityName = "X")
        val found = assertNotNull(read { repository.findByTransactionId("t-1") })
        assertEquals("12.50", found.amountImpact?.toPlainString())
        assertEquals("X", found.entityName)
        assertNull(read { repository.findByTransactionId("nope") })
    }

    @Test
    fun `each paginated filter alone narrows the page and the total`() {
        seedMixed()
        assertEquals(listOf("t-3", "t-1"), txIds(pq { copy(employeeId = "e1") }))
        assertEquals(listOf("t-2"), txIds(pq { copy(employeeNumber = "1002") }))
        assertEquals(listOf("t-3", "t-2"), txIds(pq { copy(operation = "VOID_BILL") }))
        assertEquals(listOf("t-1"), txIds(pq { copy(entityType = "ORDER") }))
        assertEquals(listOf("t-2"), txIds(pq { copy(entityId = "b-1") }))
        assertEquals(listOf("t-1"), txIds(pq { copy(entityName = "CAPPU") }))
        assertEquals(listOf("t-3", "t-2"), txIds(pq { copy(fromDate = "2026-06-02T00:00:00") }))
        assertEquals(listOf("t-2", "t-1"), txIds(pq { copy(toDate = "2026-06-02T23:59:59") }))
        assertEquals(listOf("t-2"), txIds(pq { copy(authorizationType = "TEMPORARY_SESSION") }))
        assertEquals(2L, paged(pq { copy(operation = "VOID_BILL") }).first)
        assertEquals(3L, paged(pq { this }).first)
    }

    @Test
    fun `filters combine with and and results are newest first`() {
        seedMixed()
        assertEquals(listOf("t-3", "t-2", "t-1"), txIds(pq { this }))
        assertEquals(listOf("t-3"), txIds(pq { copy(operation = "VOID_BILL", employeeId = "e1") }))
        assertEquals(emptyList(), txIds(pq { copy(operation = "VOID_BILL", entityType = "ORDER") }))
    }

    @Test
    fun `a blank authorization type means no filter`() {
        seedMixed()
        assertEquals(3, txIds(pq { copy(authorizationType = "") }).size)
        assertEquals(3, txIds(pq { copy(authorizationType = "  ") }).size)
    }

    @Test
    fun `the search covers all six columns case-insensitively`() {
        seed("TXN-ABC", entityName = "A")
        seed("t-2", entityName = "B", reason = "Manager Void")
        seed("t-3", entityName = "C", changesSummary = "Price Lowered")
        seed("t-4", entityName = "D", employeeNumber = "9999")
        seed("t-5", entityName = "Cappuccino")
        seed("t-6", entityName = "F", entityId = "Ent-XYZ")

        fun search(term: String) = txIds(pq { copy(search = term) })
        assertEquals(listOf("TXN-ABC"), search("abc"))
        assertEquals(listOf("t-2"), search("VOID"))
        assertEquals(listOf("t-3"), search("lowered"))
        assertEquals(listOf("t-4"), search("9999"))
        assertEquals(listOf("t-5"), search("CAPPU"))
        assertEquals(listOf("t-6"), search("ent-xyz"))
        assertEquals(6, txIds(pq { copy(search = "  ") }).size)
    }

    @Test
    fun `amount bounds compare numerically and are inclusive`() {
        seed("t-9", amount = "9.00")
        seed("t-10", amount = "10.00")
        seed("t-100", amount = "100.00")
        seed("t-null", amount = null)
        // "9.50" sorts after "10.00" as text; the comparison must be numeric.
        assertEquals(setOf("t-10", "t-100"), txIds(pq { copy(amountMin = "9.50") }).toSet())
        assertEquals(setOf("t-9", "t-10"), txIds(pq { copy(amountMax = "10.00") }).toSet())
        assertEquals(listOf("t-10"), txIds(pq { copy(amountMin = "9.50", amountMax = "10.00") }))
        assertEquals(4, txIds(pq { copy(amountMin = "abc") }).size)
        assertEquals(4, txIds(pq { copy(amountMax = "x") }).size)
    }

    @Test
    fun `pagination returns the requested page and the full total`() {
        seedMixed()
        val first = paged(pq { copy(page = 0, pageSize = 2) })
        val second = paged(pq { copy(page = 1, pageSize = 2) })
        assertEquals(3L, first.first)
        assertEquals(listOf("t-3", "t-2"), first.second.map { it.transactionId })
        assertEquals(listOf("t-1"), second.second.map { it.transactionId })
    }

    @Test
    fun `findByQuery filters, orders newest first and honours the limit`() {
        seedMixed()

        fun q(block: TransactionAuditDto.TransactionAuditQueryDto.() -> TransactionAuditDto.TransactionAuditQueryDto) =
            read { repository.findByQuery(TransactionAuditDto.TransactionAuditQueryDto().block()).map { it.transactionId } }
        assertEquals(listOf("t-3", "t-2", "t-1"), q { this })
        assertEquals(listOf("t-3", "t-1"), q { copy(employeeId = "e1") })
        assertEquals(listOf("t-2"), q { copy(authorizingManagerId = "m-1") })
        assertEquals(listOf("t-3", "t-2"), q { copy(operation = "VOID_BILL") })
        assertEquals(listOf("t-1"), q { copy(entityType = "ORDER", entityId = "o-1") })
        assertEquals(listOf("t-3", "t-2"), q { copy(fromDate = "2026-06-02T00:00:00") })
        assertEquals(listOf("t-2", "t-1"), q { copy(toDate = "2026-06-02T23:59:59") })
        assertEquals(listOf("t-3"), q { copy(limit = 1) })
    }

    @Test
    fun `findByEmployee honours the limit and orders newest first`() {
        seedMixed()
        seed("t-4", employeeId = "e1", timestamp = "2026-06-04T10:00:00")
        assertEquals(listOf("t-4", "t-3", "t-1"), read { repository.findByEmployee("e1", 10).map { it.transactionId } })
        assertEquals(listOf("t-4", "t-3"), read { repository.findByEmployee("e1", 2).map { it.transactionId } })
    }

    @Test
    fun `findByEntity returns the entity's rows newest first`() {
        seed("t-1", entityType = "ORDER", entityId = "o-1", timestamp = "2026-06-01T10:00:00")
        seed("t-2", entityType = "ORDER", entityId = "o-1", timestamp = "2026-06-02T10:00:00")
        seed("t-3", entityType = "BILL", entityId = "o-1")
        assertEquals(listOf("t-2", "t-1"), read { repository.findByEntity("ORDER", "o-1").map { it.transactionId } })
    }
}
