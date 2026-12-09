package org.example.project.audit

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.setup.EntryLogDto
import org.example.project.core.domain.enums.setup.LogOperation
import org.example.project.core.domain.enums.websocket.ChangeEntityType
import org.example.project.features.audit.data.repository.EntryLogRepositoryImpl
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.services.entryLogRow
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/** Verifies case-insensitive global search across entityName, entityId, message. On TestDb. */
@Tag("testdb")
class EntryLogSearchFilterTest {
    private lateinit var db: TestDbScope
    private val repository by lazy { EntryLogRepositoryImpl(db.engine) }

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
    }

    @AfterEach
    fun tearDown() = db.close()

    private fun insert(
        entityId: String,
        entityName: String,
        message: String?,
    ) = db.entryLogRow(ChangeEntityType.PRODUCT, LogOperation.CREATE, entityId, entityName, LocalDateTime(2026, 6, 1, 10, 0, 0), message)

    private fun searchIds(term: String?): List<String> =
        db.seed.read {
            repository
                .findPaginated(EntryLogDto.EntryLogQueryDto(search = term))
                .second
                .map { it.entityId }
        }

    @Test
    fun `search matches entityName case-insensitively`() =
        runBlocking {
            insert("p-1", "Cappuccino", "created")
            insert("p-2", "Espresso", "created")
            assertEquals(listOf("p-1"), searchIds("cappu"))
        }

    @Test
    fun `search matches entityId`() =
        runBlocking {
            insert("ORDER-999", "Table 5", null)
            insert("ORDER-111", "Table 6", null)
            assertEquals(listOf("ORDER-999"), searchIds("999"))
        }

    @Test
    fun `search matches message`() =
        runBlocking {
            insert("p-1", "Item", "price changed to 9.99")
            insert("p-2", "Item2", "name changed")
            assertEquals(listOf("p-1"), searchIds("price"))
        }

    @Test
    fun `blank search returns all rows`() =
        runBlocking {
            insert("p-1", "A", null)
            insert("p-2", "B", null)
            assertEquals(2, searchIds("  ").size)
        }
}
