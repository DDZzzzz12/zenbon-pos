package org.example.project.audit

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.enums.setup.LogOperation
import org.example.project.core.domain.enums.websocket.ChangeEntityType
import org.example.project.features.audit.data.repository.EntryLogRepositoryImpl
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.services.closeAudited
import org.example.project.testutils.seed.services.logOperation
import org.example.project.testutils.seed.services.openAuditedScope
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * Verifies the change-feed sequence/retention queries on [EntryLogRepositoryImpl]:
 * getChangesSince (client-synced rows only, ascending by id), minSeq/maxSeq.
 * On TestDb.
 */
@Tag("testdb")
class ChangeFeedRepositoryTest {
    private lateinit var db: TestDbScope
    private val repository by lazy { EntryLogRepositoryImpl(db.engine) }

    @BeforeEach
    fun setup() {
        db = openAuditedScope()
    }

    @AfterEach
    fun tearDown() = db.closeAudited()

    private fun insertLog(
        type: ChangeEntityType,
        operation: LogOperation,
        entityId: String,
    ) = db.logOperation(type, operation, entityId)

    @Test
    fun `getChangesSince returns only client-synced rows in ascending id order`() =
        runBlocking {
            insertLog(ChangeEntityType.PRODUCT, LogOperation.CREATE, "p1")
            insertLog(ChangeEntityType.EMPLOYEE, LogOperation.CREATE, "e1") // audit-only, clientSynced=false
            insertLog(ChangeEntityType.PRODUCT, LogOperation.UPDATE, "p1")

            val changes = db.seed.read { repository.getChangesSince(0, 100) }

            assertEquals(2, changes.size, "EMPLOYEE row must be excluded (clientSynced=false)")
            assertTrue(changes.all { it.type == ChangeEntityType.PRODUCT }, "only PRODUCT rows expected")
            assertEquals(
                listOf(LogOperation.CREATE, LogOperation.UPDATE),
                changes.map { it.operation },
                "rows must be ascending by id (insertion order)",
            )
            val ids = changes.map { it.id }
            assertEquals(ids.sorted(), ids, "ids must be ascending")
        }

    @Test
    fun `getChangesSince honours sinceSeq and excludes ERROR rows`() =
        runBlocking {
            insertLog(ChangeEntityType.PRODUCT, LogOperation.CREATE, "p1")
            insertLog(ChangeEntityType.PRODUCT, LogOperation.ERROR, "p2") // error rows excluded
            insertLog(ChangeEntityType.PRODUCT, LogOperation.UPDATE, "p3")

            val all = db.seed.read { repository.getChangesSince(0, 100) }
            assertEquals(2, all.size, "ERROR rows must be excluded")

            val firstId = all.first().id
            val afterFirst = db.seed.read { repository.getChangesSince(firstId, 100) }
            assertEquals(1, afterFirst.size, "sinceSeq is exclusive")
            assertTrue(afterFirst.all { it.id > firstId })
        }

    @Test
    fun `minSeq and maxSeq are non-null and ordered after inserts`() =
        runBlocking {
            assertEquals(null, db.seed.read { repository.minSeq() }, "minSeq null when empty")
            assertEquals(null, db.seed.read { repository.maxSeq() }, "maxSeq null when empty")

            insertLog(ChangeEntityType.PRODUCT, LogOperation.CREATE, "p1")
            insertLog(ChangeEntityType.PRODUCT, LogOperation.UPDATE, "p2")

            val min = db.seed.read { repository.minSeq() }
            val max = db.seed.read { repository.maxSeq() }
            assertNotNull(min)
            assertNotNull(max)
            assertTrue(min!! <= max!!, "min must be <= max")
        }
}
