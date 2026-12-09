package org.example.project.features.voucher

import app.cash.sqldelight.db.QueryResult
import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestEngines
import org.example.project.money.Decimal
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * Runs [VoucherRepositoryContract] on PostgreSQL: a fresh embedded database per test with the `:ecr-pgcheck`
 * schema. Also proves the Kotlin statistics equal what PostgreSQL's own `SUM` returns for the same rows,
 * the figures the former Exposed repository read.
 */
class VoucherRepositoryPostgresTest : VoucherRepositoryContract() {
    override fun newEngine(): DatabaseEngine = EcrTestEngines.postgres()

    @Test
    fun `statistics equal Postgres SUM`() {
        seedStatisticsFixture()
        assertStatisticsEqualPostgresSum()
    }

    @Test
    fun `statistics equal Postgres SUM over many small values`() {
        seedManySmallValues()
        assertStatisticsEqualPostgresSum()
    }

    private fun assertStatisticsEqualPostgresSum() {
        val stats = write { repository.statistics() }
        val issued = pgSum("original_value", "TRUE")
        val remaining = pgSum("remaining_value", "status = 'ACTIVE' AND fully_redeemed_at IS NULL")
        val invalidated = pgSum("original_value", "status = 'INVALIDATED'")

        assertEquals(0, Decimal.parse(stats.totalValueIssued).compareTo(issued), "issued ${stats.totalValueIssued} vs $issued")
        assertEquals(0, Decimal.parse(stats.totalValueRemaining).compareTo(remaining), "remaining ${stats.totalValueRemaining} vs $remaining")
        assertEquals(
            0,
            Decimal.parse(stats.totalValueInvalidated).compareTo(invalidated),
            "invalidated ${stats.totalValueInvalidated} vs $invalidated",
        )
        assertEquals(0, Decimal.parse(stats.totalValueRedeemed).compareTo(issued - remaining - invalidated), "redeemed")
    }

    /** PostgreSQL's `SUM` of [column] over the rows matching [where], as exact text; NULL (no rows) is zero. */
    private fun pgSum(
        column: String,
        where: String,
    ): Decimal =
        write {
            engine.driver
                .executeQuery(null, "SELECT CAST(SUM($column) AS TEXT) FROM voucher WHERE $where", { cursor ->
                    cursor.next()
                    QueryResult.Value(cursor.getString(0))
                }, 0)
                .value
        }?.let(Decimal::parse) ?: Decimal.ZERO
}
