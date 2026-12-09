package org.example.project.features.audit

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.setup.EntryLogDto
import org.example.project.core.domain.enums.setup.LogOperation
import org.example.project.core.domain.enums.websocket.ChangeEntityType
import org.example.project.db.DatabaseEngine
import org.example.project.db.insertEmployee
import org.example.project.features.audit.data.repository.EntryLogRepositoryImpl
import org.example.project.features.audit.domain.models.EntryLogRecord
import org.example.project.features.audit.domain.repository.EntryLogRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Behaviour [EntryLogRepositoryImpl] must show on every engine. Subclasses supply a fresh, empty database
 * with the platform schema per test through [newEngine]. Rows are seeded with raw SQL (explicit
 * `created_at`, stale enum values), independent of the code under test.
 */
abstract class EntryLogRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    private lateinit var engine: DatabaseEngine
    private lateinit var repository: EntryLogRepository

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = EntryLogRepositoryImpl(engine)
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
        number: String,
    ) = write {
        insertEmployee(engine.driver, id, "user$number", number)
    }

    /** Inserts a row with an explicit timestamp; returns its generated id. */
    private fun seed(
        type: String = "PRODUCT",
        operation: String = "CREATE",
        entityId: String = "1",
        entityName: String = "Pizza",
        message: String? = null,
        employee: UUID? = null,
        createdAt: String = "2026-11-05T10:00:00.000000",
    ): Long =
        write {
            engine.driver.execute(
                null,
                "INSERT INTO entry_log (\"type\", operation, entity_id, entity_name, message, employee_id, created_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                7,
            ) {
                bindString(0, type)
                bindString(1, operation)
                bindString(2, entityId)
                bindString(3, entityName)
                bindString(4, message)
                bindString(5, employee?.toString())
                bindString(6, createdAt)
            }
            engine.sql.lastInsertId()
        }

    private fun page(
        query: EntryLogDto.EntryLogQueryDto = EntryLogDto.EntryLogQueryDto(),
        cursor: Pair<LocalDateTime, Long>? = null,
    ) = read { repository.findPaginated(query, cursor?.first, cursor?.second) }

    private fun ids(query: EntryLogDto.EntryLogQueryDto) = page(query).second.map { it.id }

    private fun seedMixed(): Map<String, Long> {
        seedEmployee(ada, "1001")
        seedEmployee(bob, "1002")
        return mapOf(
            "pizza" to seed("PRODUCT", "CREATE", "1", "Kaffee Crema", "price set", ada, "2026-11-01T08:00:00.000000"),
            "cat" to seed("CATEGORY", "UPDATE", "2", "Drinks", "renamed", bob, "2026-11-02T08:00:00.000000"),
            "del" to seed("PRODUCT", "DELETE", "3", "Old Pasta", null, null, "2026-11-03T08:00:00.000000"),
        )
    }

    @Test
    fun `each filter alone narrows the page and the total`() {
        val r = seedMixed()

        fun q(block: EntryLogDto.EntryLogQueryDto.() -> EntryLogDto.EntryLogQueryDto) = EntryLogDto.EntryLogQueryDto().block()
        assertEquals(listOf(r["del"], r["pizza"]), ids(q { copy(type = "PRODUCT") }))
        assertEquals(listOf(r["cat"]), ids(q { copy(operation = "UPDATE") }))
        assertEquals(listOf(r["pizza"]), ids(q { copy(entityId = "1") }))
        assertEquals(listOf(r["cat"]), ids(q { copy(employeeNumber = "1002") }))
        assertEquals(listOf(r["del"], r["cat"]), ids(q { copy(fromDate = "2026-11-02T00:00:00") }))
        assertEquals(listOf(r["cat"], r["pizza"]), ids(q { copy(toDate = "2026-11-02T23:59:59") }))
        assertEquals(listOf(r["del"]), ids(q { copy(search = "PASTA") }))
        assertEquals(listOf(r["cat"]), ids(q { copy(search = "renamed") }))
        assertEquals(listOf(r["cat"]), ids(q { copy(search = "2") }))
        assertEquals(2L, page(q { copy(type = "PRODUCT") }).first)
        assertEquals(3L, page().first)
    }

    @Test
    fun `an entity name filter is case-insensitive`() {
        val r = seedMixed()
        assertEquals(listOf(r["pizza"]), ids(EntryLogDto.EntryLogQueryDto(entityName = "kaffee")))
        assertEquals(listOf(r["pizza"]), ids(EntryLogDto.EntryLogQueryDto(entityName = "CREMA")))
    }

    @Test
    fun `filters combine with and`() {
        val r = seedMixed()
        val combined =
            EntryLogDto.EntryLogQueryDto(type = "PRODUCT", operation = "DELETE", fromDate = "2026-11-01T00:00:00", search = "old")
        assertEquals(listOf(r["del"]), ids(combined))
        assertEquals(emptyList(), ids(combined.copy(employeeNumber = "1001")))
        assertEquals(0L, page(combined.copy(employeeNumber = "1001")).first)
    }

    @Test
    fun `offset paging returns a look-ahead row and a stable total`() {
        seedMixed()
        val first = page(EntryLogDto.EntryLogQueryDto(page = 0, pageSize = 2))
        val second = page(EntryLogDto.EntryLogQueryDto(page = 1, pageSize = 2))
        assertEquals(3, first.second.size)
        assertEquals(1, second.second.size)
        assertEquals(3L, first.first)
        assertEquals(3L, second.first)
    }

    @Test
    fun `keyset paging over rows sharing one timestamp has no gaps or duplicates`() {
        val same = "2026-11-05T10:00:00.000000"
        val a = seed(entityId = "a", createdAt = same)
        val b = seed(entityId = "b", createdAt = same)
        val c = seed(entityId = "c", createdAt = same)
        val older = seed(entityId = "old", createdAt = "2026-11-04T10:00:00.000000")

        val query = EntryLogDto.EntryLogQueryDto(pageSize = 1)
        val seen = mutableListOf<Long>()
        var cursor: Pair<LocalDateTime, Long>? = null
        repeat(4) {
            val (total, rows) = page(query, cursor)
            assertEquals(4L, total, "the total is the same on every page")
            val row = rows.first()
            seen += row.id
            cursor = row.createdAt to row.id
        }
        assertEquals(listOf(c, b, a, older), seen)
        assertEquals(emptyList(), page(query, cursor).second)
    }

    @Test
    fun `changesSince excludes error and non-synced types and ascends`() {
        val synced = ChangeEntityType.entries.first { it.clientSynced }
        val unsynced = ChangeEntityType.entries.first { !it.clientSynced }
        val one = seed(type = synced.name, entityId = "1")
        seed(type = synced.name, operation = "ERROR", entityId = "2")
        seed(type = unsynced.name, entityId = "3")
        val four = seed(type = synced.name, operation = "DELETE", entityId = "4")

        assertEquals(listOf(one, four), read { repository.getChangesSince(0, 100).map { it.id } })
        assertEquals(listOf(four), read { repository.getChangesSince(one, 100).map { it.id } })
        assertEquals(listOf(one), read { repository.getChangesSince(0, 1).map { it.id } })
        assertEquals(four, read { repository.maxClientSyncedSeq() })
    }

    @Test
    fun `min and max ids are null on an empty table and the bounds otherwise`() {
        assertNull(read { repository.minSeq() })
        assertNull(read { repository.maxSeq() })
        assertNull(read { repository.maxClientSyncedSeq() })

        val first = seed()
        val last = seed(entityId = "2")
        assertEquals(first, read { repository.minSeq() })
        assertEquals(last, read { repository.maxSeq() })
    }

    @Test
    fun `retention deletes only rows older than the cutoff`() {
        val old = seed(entityId = "old", createdAt = "2026-08-01T00:00:00.000000")
        val kept = seed(entityId = "new", createdAt = "2026-11-01T00:00:00.000000")

        val removed = write { repository.deleteOlderThan(LocalDateTime(2026, 9, 1, 0, 0)) }

        assertEquals(1, removed)
        assertEquals(listOf(kept), page().second.map { it.id })
        assertTrue(old != kept)
    }

    @Test
    fun `a stored type no constant carries reads as UNKNOWN through the page and the change feed`() {
        seed(type = "RETIRED_TYPE", operation = "RETIRED_OP", entityId = "stale")

        val fromPage: EntryLogRecord = page().second.single()
        assertEquals(ChangeEntityType.UNKNOWN, fromPage.type)
        assertEquals(LogOperation.ERROR, fromPage.operation)
        // UNKNOWN is not a synced type, so the stale row is skipped by the feed instead of failing it.
        assertEquals(emptyList(), read { repository.getChangesSince(0, 100) })
    }

    @Test
    fun `a record carries every field and the by-entity history is ascending`() {
        seedEmployee(ada, "1001")
        val first = seed(entityId = "9", entityName = "Pasta", message = "m", employee = ada, createdAt = "2026-11-01T08:00:00.500000")
        val second = seed(entityId = "9", operation = "UPDATE", createdAt = "2026-11-02T08:00:00.000000")
        seed(entityId = "other")

        val history = read { repository.getLogsByEntityId("9") }
        assertEquals(listOf(first, second), history.map { it.id })
        val row = history.first()
        assertEquals(
            EntryLogRecord(first, ChangeEntityType.PRODUCT, LogOperation.CREATE, "9", "Pasta", "m", ada, LocalDateTime(2026, 11, 1, 8, 0, 0, 500_000_000)),
            row,
        )
        assertNull(history.last().employeeId)
    }

    @Test
    fun `employeeNumbers maps known ids and omits unknown ones`() {
        seedEmployee(ada, "1001")
        assertEquals(mapOf(ada to "1001"), read { repository.employeeNumbers(listOf(ada, UUID.randomUUID())) })
        assertEquals(emptyMap(), read { repository.employeeNumbers(emptyList()) })
    }
}
