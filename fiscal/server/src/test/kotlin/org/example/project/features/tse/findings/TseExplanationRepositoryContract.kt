package org.example.project.features.tse.findings

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.tse.TseExplanationCategory
import org.example.project.core.domain.enums.tse.TseExplanationSource
import org.example.project.db.DatabaseEngine
import org.example.project.features.tse.domain.models.NewTseExplanation
import org.example.project.features.tse.domain.models.TseExplanationRecord
import org.example.project.features.tse.domain.repository.TseExplanationRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Behaviour [TseExplanationRepositoryImpl] must show on every engine. Subclasses supply a fresh, empty
 * database with the fiscal schema per test through [newEngine]. Every call runs inside the engine's own
 * write transaction, as the services run it. The repository's clock always answers [CLOCK_TIME].
 */
abstract class TseExplanationRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected open fun newRepository(engine: DatabaseEngine): TseExplanationRepository = TseExplanationRepositoryImpl(engine) { CLOCK_TIME }

    protected lateinit var engine: DatabaseEngine
    protected lateinit var repository: TseExplanationRepository

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = newRepository(engine)
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    protected fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    protected fun entry(
        serialHex: String = SERIAL,
        text: String = "Stromausfall 21.09.",
        supersedesId: Long? = null,
        employeeId: String? = "7",
        source: TseExplanationSource = TseExplanationSource.OPERATOR,
    ) = NewTseExplanation(
        tseSerialHex = serialHex,
        tanrFrom = 3,
        tanrTo = 5,
        category = TseExplanationCategory.TSE_OUTAGE,
        text = text,
        source = source,
        createdByEmployeeId = employeeId,
        supersedesId = supersedesId,
    )

    protected fun insert(new: NewTseExplanation): TseExplanationRecord = write { repository.insert(new) }

    @Test
    fun `insert returns the stored record with the clock's time`() {
        val new = entry()

        val stored = insert(new)

        assertTrue(stored.id > 0)
        val expected =
            TseExplanationRecord(
                id = stored.id,
                tseSerialHex = SERIAL,
                tanrFrom = 3,
                tanrTo = 5,
                category = TseExplanationCategory.TSE_OUTAGE,
                text = "Stromausfall 21.09.",
                source = TseExplanationSource.OPERATOR,
                createdAt = CLOCK_TIME,
                createdByEmployeeId = "7",
                supersedesId = null,
            )
        assertEquals(expected, stored)
        assertEquals(expected, write { repository.byId(stored.id) })
    }

    @Test
    fun `all is in insertion order and includes superseded entries`() {
        val system =
            insert(
                entry(
                    serialHex = OTHER_SERIAL,
                    text = "TSE-Transaktion 4 abgeschlossen",
                    employeeId = null,
                    source = TseExplanationSource.SYSTEM,
                ),
            )
        val first = insert(entry(text = "erst"))
        val correction = insert(entry(text = "korrigiert", supersedesId = first.id))

        val all = write { repository.all() }

        assertEquals(listOf(system, first, correction), all)
        assertNull(all[0].createdByEmployeeId)
        assertEquals(first.id, all[2].supersedesId)
    }

    @Test
    fun `isSuperseded is true only once a later entry names the id`() {
        val first = insert(entry(text = "erst"))
        assertFalse(write { repository.isSuperseded(first.id) })

        val correction = insert(entry(text = "korrigiert", supersedesId = first.id))

        assertTrue(write { repository.isSuperseded(first.id) })
        assertFalse(write { repository.isSuperseded(correction.id) })
    }

    @Test
    fun `byId of an unknown id is null`() {
        insert(entry())

        assertNull(write { repository.byId(9_999) })
    }

    protected companion object {
        val SERIAL = "2D2F88FBC30BBC9ACEB75C28E212105996786C7A0A08B2C6CF74306EDC75EC48"
        val OTHER_SERIAL = "AB".repeat(32)
        val CLOCK_TIME: LocalDateTime = LocalDateTime.parse("2026-09-22T10:15:30.123456")
    }
}
