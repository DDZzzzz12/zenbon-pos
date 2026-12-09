package org.example.project.features.table

import app.cash.sqldelight.db.QueryResult
import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestEngines
import org.example.project.money.Decimal
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Runs [RTableRepositoryContract] on PostgreSQL (a fresh embedded database per test with the `:ecr-pgcheck`
 * schema and production's `r_table.current_table_session_id` foreign key), plus the case only an engine with
 * row locks can run (a lock on one table does not hold up a lock on another) and the proof that the Kotlin
 * open amounts equal what PostgreSQL's own `SUM` returns for the same rows, the figure the former Exposed read used.
 */
class RTableRepositoryPostgresTest : RTableRepositoryContract() {
    override fun newEngine(): DatabaseEngine = EcrTestEngines.postgres()

    @Test
    fun `a lock on one table does not wait for a lock on another`() {
        val first = table()
        val second = table()

        val (aCommitting, bLocked) = race(first, second)

        assertTrue(bLocked < aCommitting, "B waited for A although they locked different tables")
    }

    @Test
    fun `openAmounts equal Postgres SUM`() {
        val (first, second, third) = seedOpenAmounts()

        val amounts = write { repository.openAmounts(listOf(first, second, third)) }
        val sums = pgOpenSums()

        assertEquals(sums.keys, amounts.keys)
        sums.forEach { (session, sum) ->
            assertEquals(0, amounts.getValue(session).compareTo(sum), "session $session: ${amounts[session]} vs $sum")
        }
    }

    /** PostgreSQL's `SUM(final_price)` of the OPEN lines per session, as exact text. */
    private fun pgOpenSums(): Map<Long, Decimal> =
        write {
            engine.driver
                .executeQuery(
                    null,
                    "SELECT table_session_id, CAST(SUM(final_price) AS TEXT) FROM t_order_item WHERE item_status = 'OPEN' " +
                        "GROUP BY table_session_id",
                    { cursor ->
                        val sums = mutableMapOf<Long, Decimal>()
                        while (cursor.next().value) sums[cursor.getLong(0)!!] = Decimal.parse(cursor.getString(1)!!)
                        QueryResult.Value(sums.toMap())
                    },
                    0,
                ).value
        }
}
