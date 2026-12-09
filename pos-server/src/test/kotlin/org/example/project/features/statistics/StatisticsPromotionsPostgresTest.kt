package org.example.project.features.statistics

import kotlinx.datetime.LocalDate
import kotlinx.datetime.atTime
import org.example.project.core.domain.enums.promotion.DiscountType
import org.example.project.core.domain.enums.promotion.PromotionScope
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.platform.billRow
import org.example.project.testutils.seed.platform.row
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
 * Runs the promotions grouped query (`getPromotionBreakdown`) against a real PostgreSQL (zonky
 * embedded PG). The grouping uses `COALESCE(zbon.end_time, now)` — Postgres enforces the
 * grouped SELECT expression to match the GROUP BY expression exactly, so a bound-parameter fallback
 * (a fresh `$N` per occurrence) would throw "must appear in the GROUP BY clause". H2 tolerated it.
 * The assertion that matters is that the query *executes*.
 */
@Tag("testdb")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("Promotions grouped query runs on real PostgreSQL")
class StatisticsPromotionsPostgresTest {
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
        val tws = db.seed.tableWithSessionRef("PGPRO")
        val zbon =
            db.seed.zBonRef(
                shop = shop,
                employee = admin,
                start = day.atTime(0, 0, 0),
                end = day.atTime(23, 59, 59),
                nummer = 1L,
            )
        run {
            val session = tws.session
            val bill =
                db.seed.billRow(
                    "employee_id" to session.employeeId,
                    "table_session" to session.id,
                    "bill_number" to "PGPRO-1",
                    "bill_amount" to BigDecimal("20.0000"),
                    "paid_amount" to BigDecimal("20.0000"),
                    "start_time" to day.atTime(12, 0, 0),
                    "end_time" to day.atTime(12, 0, 0),
                    "is_training" to false,
                    "zbon_id" to zbon.id,
                )
            val happyHourId =
                db.seed
                    .row(
                        "promotion",
                        "name" to "Happy Hour -20%",
                        "discount_type" to DiscountType.PERCENTAGE,
                        "discount_value" to BigDecimal("20.0000"),
                        "scope" to PromotionScope.BILL_WIDE,
                        "valid_from" to day.atTime(0, 0, 0),
                        "created_by" to admin.id,
                        "created_at" to day.atTime(0, 0, 0),
                    ).id
            db.seed.row(
                "bill_promotion",
                "bill_id" to bill.id,
                "promotion_id" to happyHourId,
                "deducted_amount" to BigDecimal("4.0000"),
                "applied_by" to admin.id,
                "applied_at" to day.atTime(12, 0, 0),
            )
            db.seed.row(
                "bill_promotion",
                "bill_id" to bill.id,
                "promotion_id" to happyHourId,
                "deducted_amount" to BigDecimal("4.0000"),
                "applied_by" to admin.id,
                "applied_at" to day.atTime(12, 0, 0),
            )
        }
    }

    @AfterAll
    fun stopDatabase() {
        db.close()
    }

    @Test
    fun `getPromotionBreakdown grouped query executes and attributes by the Z-Bon day`() {
        val promotions =
            db.seed.read {
                repo.getPromotionBreakdown(windowStart, windowEnd, "EUR", trainingOnly = false)
            }
        val happyHour = promotions.single { it.name == "Happy Hour -20%" }
        assertEquals(2L, happyHour.timesApplied, "two bill_promotion rows in the Z-Bon window")
        // SUM(DECIMAL(19,4)) keeps scale 4 on Postgres ("8.0000") vs 2 on H2 ("8.00") — compare
        // numerically, exactly like the H2 attribution test's assertMoney.
        assertEquals(
            0,
            BigDecimal("8.00").compareTo(BigDecimal(happyHour.totalDeducted)),
            "Σ 4.00 + 4.00",
        )
    }
}
