package org.example.project.features.customexport

import app.cash.sqldelight.db.QueryResult
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.features.customexport.data.repository.ExportDefinitionRepositoryImpl
import org.example.project.features.customexport.domain.models.ExportDefinitionFieldRecord
import org.example.project.features.customexport.domain.models.NewExportDefinition
import org.example.project.features.customexport.domain.repository.ExportDefinitionRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Behaviour [ExportDefinitionRepositoryImpl] must show on every engine. Subclasses supply a fresh, empty
 * database with the backoffice schema per test through [newEngine]. Every call runs inside the engine's own
 * write transaction, as the services run it.
 */
abstract class ExportDefinitionRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    protected lateinit var repository: ExportDefinitionRepository
    private var shop = 0L
    private var otherShop = 0L

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = ExportDefinitionRepositoryImpl(engine)
        shop = write { insertShop() }
        otherShop = write { insertShop() }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    protected fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun insertShop(): Long {
        engine.driver.execute(null, "INSERT INTO shop_info DEFAULT VALUES", 0)
        return engine.sql.lastInsertId()
    }

    private fun scalar(sql: String): Long =
        engine.driver
            .executeQuery(
                null,
                sql,
                { cursor ->
                    cursor.next()
                    QueryResult.Value(checkNotNull(cursor.getLong(0)))
                },
                0,
            ).value

    private fun field(
        key: String,
        position: Int,
    ) = ExportDefinitionFieldRecord(key, position, "H $key")

    private fun new(
        name: String = "Export",
        shopId: Long = shop,
        fields: List<ExportDefinitionFieldRecord> = listOf(field("a", 0)),
        dateFrom: LocalDateTime? = null,
        dateTo: LocalDateTime? = null,
    ) = NewExportDefinition(shopId, name, "partner", "emp-1", dateFrom, dateTo, null, fields)

    @Test
    fun `create then findById returns every field in position order`() {
        val created = write { repository.create(new(fields = listOf(field("c", 2), field("a", 0), field("b", 1)))) }
        val found = assertNotNull(write { repository.findById(created.id) })

        assertEquals(created, found)
        assertEquals(listOf("a", "b", "c"), found.fields.map { it.fieldKey })
        assertEquals(listOf(0, 1, 2), found.fields.map { it.position })
        assertEquals("H b", found.fields[1].heading)
        assertEquals(shop, found.shopId)
        assertEquals("Export", found.name)
        assertEquals("partner", found.subjectKey)
        assertEquals("emp-1", found.createdByEmployeeId)
        assertNull(found.enabledToggles)
        assertNull(found.updatedAt)
    }

    @Test
    fun `enabled toggles and date bounds round-trip`() {
        val from = LocalDateTime(2026, 1, 2, 3, 4, 5)
        val to = LocalDateTime(2026, 12, 31, 23, 59, 59)
        val created = write { repository.create(new(dateFrom = from, dateTo = to).copy(enabledToggles = """["x","y"]""")) }
        val found = assertNotNull(write { repository.findById(created.id) })

        assertEquals(from, found.dateFrom)
        assertEquals(to, found.dateTo)
        assertEquals("""["x","y"]""", found.enabledToggles)
    }

    @Test
    fun `listForShop orders by name then id, filters by shop and loads every definition's fields`() {
        write {
            repository.create(new(name = "B", fields = listOf(field("b2", 1), field("b1", 0))))
            repository.create(new(name = "A", fields = listOf(field("a1", 0))))
            repository.create(new(name = "B", fields = listOf(field("b3", 0))))
            repository.create(new(name = "Z other shop", shopId = otherShop))
        }

        val listed = write { repository.listForShop(shop) }

        assertEquals(listOf("A", "B", "B"), listed.map { it.name })
        assertTrue(listed[1].id < listed[2].id)
        assertEquals(listOf("a1"), listed[0].fields.map { it.fieldKey })
        assertEquals(listOf("b1", "b2"), listed[1].fields.map { it.fieldKey })
        assertEquals(listOf("b3"), listed[2].fields.map { it.fieldKey })
        assertEquals(listOf("Z other shop"), write { repository.listForShop(otherShop) }.map { it.name })
    }

    @Test
    fun `update replaces header and fields with fewer reordered ones and stamps updated_at`() {
        val created = write { repository.create(new(fields = listOf(field("a", 0), field("b", 1), field("c", 2)))) }

        val updated =
            assertNotNull(
                write {
                    repository.update(
                        created.id,
                        new(name = "Renamed", fields = listOf(field("c", 5), field("a", 1)), dateFrom = LocalDateTime(2026, 3, 3, 0, 0, 0))
                            .copy(shopId = otherShop, createdByEmployeeId = "someone-else"),
                    )
                },
            )

        assertEquals("Renamed", updated.name)
        assertEquals(listOf("a", "c"), updated.fields.map { it.fieldKey })
        assertEquals(LocalDateTime(2026, 3, 3, 0, 0, 0), updated.dateFrom)
        assertNotNull(updated.updatedAt)
        // Shop and author never change on update.
        assertEquals(shop, updated.shopId)
        assertEquals("emp-1", updated.createdByEmployeeId)
        assertEquals(created.createdAt, updated.createdAt)
        assertEquals(updated, write { repository.findById(created.id) })
        assertEquals(2L, scalar("SELECT COUNT(*) FROM export_definition_field"))
    }

    @Test
    fun `delete cascades to the fields, an unknown id is false`() {
        val created = write { repository.create(new(fields = listOf(field("a", 0), field("b", 1)))) }
        val kept = write { repository.create(new(name = "Keep")) }

        assertTrue(write { repository.delete(created.id) })
        assertNull(write { repository.findById(created.id) })
        assertFalse(write { repository.delete(created.id) })
        assertEquals(1L, scalar("SELECT COUNT(*) FROM export_definition_field"))
        assertNotNull(write { repository.findById(kept.id) })
    }

    @Test
    fun `updating an unknown id returns null`() {
        assertNull(write { repository.update(999, new()) })
    }
}
