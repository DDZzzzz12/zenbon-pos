package org.example.project.features.statistics

import kotlinx.datetime.LocalDate
import kotlinx.datetime.atTime
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.platform.billRow
import org.example.project.testutils.seed.platform.statisticsRepository
import org.example.project.testutils.seed.platform.tableWithSessionRef
import org.example.project.testutils.seed.platform.zBonRef
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.koin.core.context.stopKoin
import java.math.BigDecimal
import kotlin.test.assertEquals

/**
 * Runs `getSalesTrends` against a real PostgreSQL (zonky embedded PG).
 *
 * The Z-Bon attribution groups by `COALESCE(zbon.end_time, bill.end_time).date()`. Both branches
 * are plain table columns, so the SELECT and GROUP BY render identically by construction — the
 * bound-parameter mismatch that once made Postgres throw "end_time must appear in the GROUP BY
 * clause" (while H2 stayed green) is structurally gone. This test keeps exercising the real dialect
 * so a regression there still fails loudly. Run with `-PincludePostgres` / the `postgres` tag.
 */
@Tag("testdb")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("StatisticsRepositoryImpl.getSalesTrends runs on real PostgreSQL")
class StatisticsTrendsPostgresTest {
    private lateinit var db: TestDbScope
    private val repo by lazy { db.statisticsRepository() }

    private val day = LocalDate(2026, 6, 10)
    private val windowStart = LocalDate(2026, 6, 1).atTime(0, 0, 0)
    private val windowEnd = LocalDate(2026, 6, 30).atTime(23, 59, 59)

    @BeforeAll
    fun startDatabase() {
        stopKoin()
        db = TestDbScope.open()

        val admin = db.seed.admin()
        val shop = db.seed.shop()
        val tws = db.seed.tableWithSessionRef("PGTRND")
        // A Z-Bon closing on 10 June, over one bill rung that day.
        val zbon =
            db.seed.zBonRef(
                shop = shop,
                employee = admin,
                start = day.atTime(0, 0, 0),
                end = day.atTime(23, 59, 59),
                nummer = 1L,
            )
        run {
            db.seed.billRow(
                "employee_id" to tws.session.employeeId,
                "table_session" to tws.session.id,
                "bill_number" to "PGTRND-1",
                "bill_amount" to BigDecimal("42.0000"),
                "paid_amount" to BigDecimal("42.0000"),
                "start_time" to day.atTime(12, 0, 0),
                "end_time" to day.atTime(12, 0, 0),
                "is_training" to false,
                "zbon_id" to zbon.id,
            )
        }
    }

    @AfterAll
    fun stopDatabase() {
        db.close()
    }

    @Test
    fun `the grouped daily query executes and attributes by the Z-Bon day`() {
        // The bug was a Postgres GROUP BY rejection, so the load-bearing assertion is simply that
        // this does not throw. The value assertions confirm attribution still works on Postgres.
        val trends =
            db.seed.read {
                repo.getSalesTrends(windowStart, windowEnd, "EUR", null, false)
            }
        assertEquals("42.00", trends.dailyRevenue["2026-06-10"], "the bill's day carries its revenue")
        assertEquals(24, trends.hourlyRevenue.size, "all 24 hour buckets present")
        assertEquals("42.00", trends.hourlyRevenue[12], "the 12:00 bill lands in hour 12 by clock time")
    }
}
