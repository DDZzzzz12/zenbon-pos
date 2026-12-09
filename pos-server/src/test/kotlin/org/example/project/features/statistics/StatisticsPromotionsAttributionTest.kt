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
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Pins that the Aktionen aggregation (`getPromotionBreakdown`) attributes bill_promotion rows by the
 * Z-Bon that booked the bill — not by the bill's own timestamp and not by `appliedAt` — and that
 * multiple applications of one promotion on the same bill group into a single line.
 *
 * Same fixture shape as the Katalog attribution test: a bill rung at 23:30 on May 31 whose Z-Bon
 * closes on June 1 is June 1's business, so its promotion rows must NOT appear in May.
 */
@Tag("testdb")
@DisplayName("Promotions Z-Bon attribution + grouping")
class StatisticsPromotionsAttributionTest {
    private lateinit var db: TestDbScope

    private val repo by lazy { db.statisticsRepository() }

    private val zbonStart = LocalDate(2026, 5, 31).atTime(23, 0, 0)
    private val zbonEnd = LocalDate(2026, 6, 1).atTime(22, 0, 0)

    private val mayStart = LocalDate(2026, 5, 1).atTime(0, 0, 0)
    private val mayEnd = LocalDate(2026, 5, 31).atTime(23, 59, 59)
    private val juneStart = LocalDate(2026, 6, 1).atTime(0, 0, 0)
    private val juneEnd = LocalDate(2026, 6, 30).atTime(23, 59, 59)

    private fun seedPromotionFixture() {
        val admin = db.seed.admin()
        val shop = db.seed.shop()
        val tws = db.seed.tableWithSessionRef("PROMO")
        val zbon =
            db.seed.zBonRef(
                shop = shop,
                employee = admin,
                start = zbonStart,
                end = zbonEnd,
                nummer = 1L,
            )

        run {
            val session = tws.session
            val bill =
                db.seed.billRow(
                    "employee_id" to session.employeeId,
                    "table_session" to session.id,
                    "bill_number" to "PROMO-1",
                    "bill_amount" to BigDecimal("20.0000"),
                    "paid_amount" to BigDecimal("20.0000"),
                    "start_time" to LocalDate(2026, 5, 31).atTime(23, 30, 0),
                    "end_time" to LocalDate(2026, 5, 31).atTime(23, 30, 0),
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
                        "valid_from" to LocalDate(2026, 1, 1).atTime(0, 0, 0),
                        "created_by" to admin.id,
                        "created_at" to LocalDate(2026, 1, 1).atTime(0, 0, 0),
                    ).id

            val freeDrinkId =
                db.seed
                    .row(
                        "promotion",
                        "name" to "Free drink",
                        "discount_type" to DiscountType.FREE_ITEM,
                        "discount_value" to BigDecimal("3.5000"),
                        "scope" to PromotionScope.ITEM_SPECIFIC,
                        "valid_from" to LocalDate(2026, 1, 1).atTime(0, 0, 0),
                        "created_by" to admin.id,
                        "created_at" to LocalDate(2026, 1, 1).atTime(0, 0, 0),
                    ).id

            // Two applications of the same promotion on one bill (bill_promotion row per application).
            db.seed.row(
                "bill_promotion",
                "bill_id" to bill.id,
                "promotion_id" to happyHourId,
                "deducted_amount" to BigDecimal("4.0000"),
                "applied_by" to admin.id,
                "applied_at" to LocalDate(2026, 5, 31).atTime(23, 30, 0),
            )
            db.seed.row(
                "bill_promotion",
                "bill_id" to bill.id,
                "promotion_id" to happyHourId,
                "deducted_amount" to BigDecimal("4.0000"),
                "applied_by" to admin.id,
                "applied_at" to LocalDate(2026, 5, 31).atTime(23, 30, 0),
            )
            db.seed.row(
                "bill_promotion",
                "bill_id" to bill.id,
                "promotion_id" to freeDrinkId,
                "deducted_amount" to BigDecimal("3.5000"),
                "applied_by" to admin.id,
                "applied_at" to LocalDate(2026, 5, 31).atTime(23, 30, 0),
            )
        }
    }

    private fun assertMoney(
        expected: String,
        actual: String,
        message: String,
    ) = assertEquals(
        0,
        BigDecimal(expected).compareTo(BigDecimal(actual)),
        "$message (expected $expected, got $actual)",
    )

    @Test
    fun `promotion rows book to the Z-Bon day and group per promotion`() =
        testDbApp(
            setupData = { scope ->
                db = scope
                seedPromotionFixture()
            },
        ) { _, _ ->
            db.seed.read {
                // May must NOT claim the late bill's promotions: its Z-Bon closed on June 1.
                val mayPromotions = repo.getPromotionBreakdown(mayStart, mayEnd, "EUR", trainingOnly = false)
                assertTrue(
                    mayPromotions.isEmpty(),
                    "May must not claim promotions from a bill whose Z-Bon closed in June",
                )

                // June owns the whole Z-Bon: one line per promotion, grouped.
                val junePromotions = repo.getPromotionBreakdown(juneStart, juneEnd, "EUR", trainingOnly = false)
                assertEquals(2, junePromotions.size, "one row per promotion")

                val happyHour = junePromotions.single { it.name == "Happy Hour -20%" }
                assertEquals(DiscountType.PERCENTAGE.name, happyHour.discountType)
                assertEquals(2L, happyHour.timesApplied, "two bill_promotion rows for the same promotion")
                assertMoney("8.00", happyHour.totalDeducted, "Σ 4.00 + 4.00")

                val freeDrink = junePromotions.single { it.name == "Free drink" }
                assertEquals(DiscountType.FREE_ITEM.name, freeDrink.discountType)
                assertEquals(1L, freeDrink.timesApplied)
                assertMoney("3.50", freeDrink.totalDeducted, "Σ 3.50")
            }
        }
}
