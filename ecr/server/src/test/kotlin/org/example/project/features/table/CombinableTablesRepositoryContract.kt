package org.example.project.features.table

import kotlinx.coroutines.runBlocking
import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestSeeds
import org.example.project.features.table.data.repository.CombinableTablesRepositoryImpl
import org.example.project.features.table.domain.repository.CombinableTablesRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Behaviour [CombinableTablesRepositoryImpl] must show on every engine; each call runs in the engine's write transaction. */
abstract class CombinableTablesRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var repository: CombinableTablesRepository

    /** Four tables with ascending ids: t1 < t2 < t3 < t4. */
    private lateinit var t: List<Long>

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = CombinableTablesRepositoryImpl(engine)
        t =
            write {
                val location = EcrTestSeeds.locationType(engine.driver)
                List(4) { EcrTestSeeds.rTable(engine.driver, location) }
            }
        assertEquals(t.sorted(), t)
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    @Test
    fun `setPartners stores each pair once as (min, max)`() {
        write { repository.setPartners(t[2], listOf(t[0], t[3])) }

        assertEquals(listOf(t[0] to t[2], t[2] to t[3]), write { repository.getAll() })
    }

    @Test
    fun `setPartners replaces every pair of the table, either side`() {
        write { repository.setPartners(t[1], listOf(t[0], t[2], t[3])) }

        write { repository.setPartners(t[1], listOf(t[3])) }

        assertEquals(listOf(t[1] to t[3]), write { repository.getAll() })
    }

    @Test
    fun `setPartners with no partners removes the pairs held on either side`() {
        write { repository.setPartners(t[1], listOf(t[0], t[2])) }

        write { repository.setPartners(t[0], emptyList()) }
        assertEquals(listOf(t[1] to t[2]), write { repository.getAll() })

        write { repository.setPartners(t[2], emptyList()) }
        assertTrue(write { repository.getAll() }.isEmpty())
    }

    @Test
    fun `getPartners is ascending and distinct`() {
        // Inserted descending, and t2 is the lower end of two pairs and the higher end of one.
        write {
            repository.setPartners(t[1], listOf(t[3], t[2], t[0]))
        }

        assertEquals(listOf(t[0], t[2], t[3]), write { repository.getPartners(t[1]) })
        assertEquals(listOf(t[1]), write { repository.getPartners(t[0]) })
        assertEquals(listOf(t[1]), write { repository.getPartners(t[3]) })
    }

    @Test
    fun `getPartners drops a repeated partner`() {
        write { repository.setPartners(t[0], listOf(t[1])) }

        assertEquals(listOf(t[1]), write { repository.getPartners(t[0]) })
        assertEquals(listOf(t[0]), write { repository.getPartners(t[1]) })
    }

    @Test
    fun `getAll and getPairsForTables are ordered by (a, b)`() {
        // Inserted against the sort order: the last pair first.
        write {
            repository.setPartners(t[3], listOf(t[2]))
            repository.setPartners(t[1], listOf(t[2], t[0]))
        }
        val expected = listOf(t[0] to t[1], t[1] to t[2], t[2] to t[3])

        assertEquals(expected, write { repository.getAll() })
        assertEquals(expected, write { repository.getPairsForTables(t.toSet()) })
    }

    @Test
    fun `getPairsForTables keeps only pairs with both ends in the set`() {
        write {
            repository.setPartners(t[0], listOf(t[1]))
            repository.setPartners(t[1], listOf(t[0], t[2]))
            repository.setPartners(t[3], listOf(t[2]))
        }

        assertEquals(listOf(t[1] to t[2], t[2] to t[3]), write { repository.getPairsForTables(setOf(t[1], t[2], t[3])) })
        assertTrue(write { repository.getPairsForTables(setOf(t[0], t[3])) }.isEmpty())
        assertTrue(write { repository.getPairsForTables(emptySet()) }.isEmpty())
    }

    @Test
    fun `removeAllForTable removes both sides`() {
        write {
            repository.setPartners(t[1], listOf(t[0], t[2]))
            repository.setPartners(t[3], listOf(t[2]))
        }

        write { repository.removeAllForTable(t[2]) }

        assertEquals(listOf(t[0] to t[1]), write { repository.getAll() })
    }
}
