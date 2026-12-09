package org.example.project.service

import org.example.project.features.table.domain.service.RTableService
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext

/**
 * `transferTable` under the table row locks, through the real services of the app graph on TestDb (real Postgres
 * since step 5 S4l; it ran on H2 before, where the row locks were H2's). Each case runs [ITERATIONS] independent table
 * sets and asserts the end state after every one; the cases themselves are [TableTransferRaces].
 *
 * The races and all their assertions run in `testDbApp`'s `setupData`, and the test block is empty on purpose:
 * `setupData` runs once the application and Koin have started and outside any transaction, which is what the
 * services and the race threads need. A failed assertion there fails the test like one in the block.
 */
@Tag("testdb")
class TableTransferConcurrencyTest {
    private fun races(
        db: TestDbScope,
        prefix: String,
    ): TableTransferRaces {
        db.seed.shop()
        val manager = db.seed.manager(employeeNumber = "${prefix}_MGR", username = "${prefix.lowercase()}_mgr")
        return TableTransferRaces(GlobalContext.get().get<RTableService>(), manager, db)
    }

    @Test
    fun `two transfers of one occupied table to two free tables`() =
        testDbApp(
            setupData = { db ->
                val races = races(db, "TTC1")
                repeat(ITERATIONS) { races.twoTransfersOfOneOccupiedTable("TTC1_$it") }
            },
        ) { _, _ -> }

    @Test
    fun `a transfer to a free table racing an open of that table`() =
        testDbApp(
            setupData = { db ->
                val races = races(db, "TTC2")
                repeat(ITERATIONS) { races.transferToFreeTableRacingItsOpen("TTC2_$it") }
            },
        ) { _, _ -> }

    @Test
    fun `a transfer into an occupied table racing a second transfer into it`() =
        testDbApp(
            setupData = { db ->
                val races = races(db, "TTC3")
                repeat(ITERATIONS) { races.twoMergesIntoOneOccupiedTable("TTC3_$it") }
            },
        ) { _, _ -> }

    private companion object {
        const val ITERATIONS = 20
    }
}
