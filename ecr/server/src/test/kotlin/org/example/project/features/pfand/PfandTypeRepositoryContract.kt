package org.example.project.features.pfand

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.features.pfand.data.repository.PfandTypeRepositoryImpl
import org.example.project.features.pfand.domain.models.PfandTypeChange
import org.example.project.features.pfand.domain.models.PfandTypeRecord
import org.example.project.features.pfand.domain.repository.PfandTypeRepository
import org.example.project.money.Decimal
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Behaviour [PfandTypeRepositoryImpl] must show on every engine; each call runs in the engine's write transaction. */
abstract class PfandTypeRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var repository: PfandTypeRepository

    /** The repository's clock; tests move it to tell writes apart. */
    private var clock = LocalDateTime(2030, 1, 1, 10, 0, 0, 0)

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        clock = LocalDateTime(2030, 1, 1, 10, 0, 0, 0)
        repository = PfandTypeRepositoryImpl(engine) { clock }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun at(hour: Int) {
        clock = LocalDateTime(2030, 1, 1, hour, 0, 0, 0)
    }

    private fun add(
        name: String,
        value: String = "0.25",
    ): PfandTypeRecord = write { repository.create(name, Decimal.parse(value), "A") }

    private fun change(
        name: String = "X",
        value: String = "0.50",
        vatClass: String = "B",
        isActive: Boolean = true,
    ) = PfandTypeChange(name, Decimal.parse(value), vatClass, isActive)

    @Test
    fun `create is active with equal timestamps at the clock and the value at scale four`() {
        val created = add("Einweg", "0.25")
        assertEquals("Einweg", created.name)
        assertEquals("0.2500", created.depositValue.toPlainString())
        assertEquals("A", created.vatClass)
        assertTrue(created.isActive)
        assertEquals(clock, created.createdAt)
        assertEquals(created.createdAt, created.updatedAt)
        assertEquals(created, write { repository.findById(created.id) })
    }

    @Test
    fun `a deposit with five decimals is stored rounded to four`() {
        assertEquals("0.1235", add("T", "0.12345").depositValue.toPlainString())
    }

    @Test
    fun `list excludes inactive unless asked and orders by id`() {
        val first = add("B")
        val second = add("A")
        val third = add("C")
        write { repository.deactivate(second.id) }

        assertEquals(listOf(first.id, third.id), write { repository.list(false) }.map { it.id })
        assertEquals(listOf(first.id, second.id, third.id), write { repository.list(true) }.map { it.id })
    }

    @Test
    fun `findActiveByName ignores inactive and returns the lowest id of two active namesakes`() {
        val inactive = add("Same")
        write { repository.deactivate(inactive.id) }
        val lowest = add("Same")
        add("Same")

        assertEquals(lowest.id, write { repository.findActiveByName("Same") }?.id)
        assertNull(write { repository.findActiveByName("Other") })
    }

    @Test
    fun `update writes every field stamps updated_at and keeps created_at`() {
        val created = add("Old")
        at(12)
        val updated = assertNotNull(write { repository.update(created.id, change("New", "0.15", "B", isActive = false)) })

        assertEquals("New", updated.name)
        assertEquals("0.1500", updated.depositValue.toPlainString())
        assertEquals("B", updated.vatClass)
        assertFalse(updated.isActive)
        assertEquals(LocalDateTime(2030, 1, 1, 12, 0, 0, 0), updated.updatedAt)
        assertEquals(created.createdAt, updated.createdAt)
    }

    @Test
    fun `update of an unknown id is null`() {
        assertNull(write { repository.update(9_999, change()) })
    }

    @Test
    fun `deactivate is true for a known id and false for an unknown one`() {
        val created = add("T")
        at(13)
        assertTrue(write { repository.deactivate(created.id) })
        val read = assertNotNull(write { repository.findById(created.id) })
        assertFalse(read.isActive)
        assertEquals(LocalDateTime(2030, 1, 1, 13, 0, 0, 0), read.updatedAt)
        assertFalse(write { repository.deactivate(9_999) })
    }
}
