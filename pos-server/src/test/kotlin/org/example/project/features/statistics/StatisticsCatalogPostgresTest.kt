package org.example.project.features.statistics

import kotlinx.datetime.LocalDate
import kotlinx.datetime.atTime
import org.example.project.core.domain.enums.bill.PaymentStatus
import org.example.project.core.domain.enums.order.ItemStatus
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
 * Runs the three Katalog grouped queries — `getBestSellers`, `getCategoryPerformance`,
 * `getExtrasBreakdown` — against a real PostgreSQL (zonky embedded PG).
 *
 * Each groups by `COALESCE(zbon.end_time, now)`. Postgres enforces that a grouped SELECT expression
 * match the GROUP BY expression exactly, so if the `now` fallback were a bound parameter (a fresh
 * `$N` per occurrence) the COALESCEs would read as different expressions and Postgres would throw
 * "end_time must appear in the GROUP BY clause". H2 tolerated it. This test pins the catalog
 * aggregations on the real dialect: the assertion that matters is that each query *executes*.
 */
@Tag("testdb")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("Catalog grouped queries run on real PostgreSQL")
class StatisticsCatalogPostgresTest {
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
        val category = db.seed.category(name = "Drinks")
        val cola =
            db.seed.product(
                categoryId = category.id,
                name = "Cola",
                productNumber = "PGCAT-COLA",
                price = "12.0000",
            )
        val vat = db.seed.defaultVatRates()[0]
        val cash = db.seed.paymentType(name = "Cash")
        val tws = db.seed.tableWithSessionRef("PGCAT")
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
                    "bill_number" to "PGCAT-1",
                    "bill_amount" to BigDecimal("24.0000"),
                    "paid_amount" to BigDecimal("24.0000"),
                    "start_time" to day.atTime(12, 0, 0),
                    "end_time" to day.atTime(12, 0, 0),
                    "is_training" to false,
                    "zbon_id" to zbon.id,
                )
            db.seed.row(
                "payment",
                "bill_id" to bill.id,
                "payment_type_id" to cash.id,
                "amount" to BigDecimal("24.0000"),
                "payment_status" to PaymentStatus.COMPLETED,
                "payment_time" to day.atTime(12, 0, 0),
                "currency" to "EUR",
            )
            val item1 =
                db.seed.row(
                    "t_order_item",
                    "table_session_id" to session.id,
                    "bill_id" to bill.id,
                    "product_id" to cola.id,
                    "unit_price" to BigDecimal("12.0000"),
                    "final_price" to BigDecimal("12.0000"),
                    "item_status" to ItemStatus.PAID,
                    "vat_id" to vat,
                    "take_away" to false,
                )
            val item2 =
                db.seed.row(
                    "t_order_item",
                    "table_session_id" to session.id,
                    "bill_id" to bill.id,
                    "product_id" to cola.id,
                    "unit_price" to BigDecimal("12.0000"),
                    "final_price" to BigDecimal("12.0000"),
                    "item_status" to ItemStatus.PAID,
                    "vat_id" to vat,
                    "take_away" to false,
                )
            db.seed.row(
                "item_extras",
                "order_item_id" to item1.id,
                "option_name_snapshot" to "Extra shot",
                "group_name_snapshot" to "Coffee",
                "quantity" to 2,
                "price_delta_snapshot" to BigDecimal("1.5000"),
            )
            db.seed.row(
                "item_extras",
                "order_item_id" to item2.id,
                "option_name_snapshot" to "Extra shot",
                "group_name_snapshot" to "Coffee",
                "quantity" to 3,
                "price_delta_snapshot" to BigDecimal("1.5000"),
            )
        }
    }

    @AfterAll
    fun stopDatabase() {
        db.close()
    }

    @Test
    fun `getBestSellers grouped query executes and attributes by the Z-Bon day`() {
        val best =
            db.seed.read {
                repo.getBestSellers(windowStart, windowEnd, "EUR", trainingOnly = false)
            }
        val cola = best.topProductsByRevenue.single()
        assertEquals("Cola", cola.productName)
        assertEquals(2, cola.quantitySold, "two Cola order-item rows in the Z-Bon window")
    }

    @Test
    fun `getCategoryPerformance grouped query executes and attributes by the Z-Bon day`() {
        val categories =
            db.seed.read {
                repo.getCategoryPerformance(windowStart, windowEnd, "EUR", trainingOnly = false)
            }
        assertEquals("Drinks", categories.categoryMetrics.single().categoryName)
    }

    @Test
    fun `getExtrasBreakdown grouped query executes and attributes by the Z-Bon day`() {
        val extras =
            db.seed.read {
                repo.getExtrasBreakdown(windowStart, windowEnd, "EUR", trainingOnly = false)
            }
        val extraShot = extras.single { it.optionName == "Extra shot" }
        assertEquals(5L, extraShot.timesChosen, "Σ quantity = 2 + 3")
    }
}
