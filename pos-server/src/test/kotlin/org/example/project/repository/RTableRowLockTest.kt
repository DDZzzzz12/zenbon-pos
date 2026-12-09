package org.example.project.repository

import org.example.project.features.table.domain.repository.RTableRepository
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * [org.example.project.features.table.domain.repository.RTableRepository.lockRow] then `findById` in one write
 * transaction: the row lock and read the table paths take before writing a table (on TestDb's Postgres since step 5 S4j).
 */
@Tag("testdb")
class RTableRowLockTest {
    @Test
    fun `lockRow then findById returns the locked table row`() {
        testDbApp(
            setupData = { db ->
                val table = db.seed.table(tableNumber = "LOCK_T1")
                val repository = db.seed.repository<RTableRepository>()
                db.seed.write {
                    assertTrue(repository.lockRow(table.id))
                    val locked = repository.findById(table.id)
                    assertEquals(table.id, locked?.id)
                    assertEquals("LOCK_T1", locked?.tableNumber)
                }
            },
        ) { _, _ -> }
    }

    @Test
    fun `lockRow is false and findById null for a missing table`() {
        testDbApp(
            setupData = { db ->
                db.seed.shop()
                val repository = db.seed.repository<RTableRepository>()
                db.seed.write {
                    assertFalse(repository.lockRow(999_999L))
                    assertNull(repository.findById(999_999L))
                }
            },
        ) { _, _ -> }
    }
}
