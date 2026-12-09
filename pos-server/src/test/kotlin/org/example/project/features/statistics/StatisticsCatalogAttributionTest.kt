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
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Pins that the Katalog aggregations (`getBestSellers`, `getCategoryPerformance`,
 * `getExtrasBreakdown`) attribute their product lines, category totals AND extras by the Z-Bon
 * that booked the bill — not by each bill's own wall-clock timestamp — and that the catalog product
 * revenue reconciles with the financial overview's gross revenue for the same window.
 *
 * A German restaurant cashes up once a day into a Z-Bon (fiscal daily close). A Z-Bon may straddle a
 * calendar boundary: a bill rung at 23:30 on day D whose Z-Bon closes on D+1 is fiscally D+1's
 * business — its products, its category, and its chosen extras all belong to D+1.
 */
@Tag("testdb")
@DisplayName("Catalog Z-Bon attribution + reconciliation")
class StatisticsCatalogAttributionTest {
    private lateinit var db: TestDbScope

    private val repo by lazy { db.statisticsRepository() }

    // A Z-Bon whose window straddles midnight: opened 2026-05-31 23:00, closed 2026-06-01 22:00.
    // Its close is on June 1, so every bill it booked (the 23:30 May-31 bill included) is June 1's
    // business.
    private val zbonStart = LocalDate(2026, 5, 31).atTime(23, 0, 0)
    private val zbonEnd = LocalDate(2026, 6, 1).atTime(22, 0, 0)

    private val mayStart = LocalDate(2026, 5, 1).atTime(0, 0, 0)
    private val mayEnd = LocalDate(2026, 5, 31).atTime(23, 59, 59)
    private val juneStart = LocalDate(2026, 6, 1).atTime(0, 0, 0)
    private val juneEnd = LocalDate(2026, 6, 30).atTime(23, 59, 59)

    /**
     * Seeds one Z-Bon (straddling midnight, closing June 1), one bill rung at 23:30 on May 31 and
     * attached to that Z-Bon, its cash payment of 24.00, two "Cola" (12.00 each) order items, and
     * three snapshotted extras rows across two options.
     */
    private fun seedCatalogFixture() {
        val admin = db.seed.admin()
        val shop = db.seed.shop()
        val category = db.seed.category(name = "Drinks")
        val cola =
            db.seed.product(
                categoryId = category.id,
                name = "Cola",
                productNumber = "CAT-COLA",
                price = "12.0000",
            )
        val vat = db.seed.defaultVatRates()[0]
        val cash = db.seed.paymentType(name = "Cash")
        val tws = db.seed.tableWithSessionRef("CATATTR")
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

            // Rung 2026-05-31 23:30 — its OWN timestamp is May, but its Z-Bon closes June 1.
            val bill =
                db.seed.billRow(
                    "employee_id" to session.employeeId,
                    "table_session" to session.id,
                    "bill_number" to "CAT-LATE",
                    "bill_amount" to BigDecimal("24.0000"),
                    "paid_amount" to BigDecimal("24.0000"),
                    "start_time" to LocalDate(2026, 5, 31).atTime(23, 30, 0),
                    "end_time" to LocalDate(2026, 5, 31).atTime(23, 30, 0),
                    "is_training" to false,
                    "zbon_id" to zbon.id,
                )
            db.seed.row(
                "payment",
                "bill_id" to bill.id,
                "payment_type_id" to cash.id,
                "amount" to BigDecimal("24.0000"),
                "payment_status" to PaymentStatus.COMPLETED,
                "payment_time" to LocalDate(2026, 5, 31).atTime(23, 30, 0),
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

            // Extras: "Extra shot" chosen 2× on item1 + 3× on item2 => timesChosen 5, added revenue
            // Σ(1.50 × qty) = 1.50*2 + 1.50*3 = 7.50. "Oat milk" chosen 1× on item1 => 1 / 0.80.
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
            db.seed.row(
                "item_extras",
                "order_item_id" to item1.id,
                "option_name_snapshot" to "Oat milk",
                "group_name_snapshot" to "Coffee",
                "quantity" to 1,
                "price_delta_snapshot" to BigDecimal("0.8000"),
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
    fun `product lines and category totals book to the Z-Bon day and reconcile with the overview`() =
        testDbApp(
            setupData = { scope ->
                db = scope
                seedCatalogFixture()
            },
        ) { _, _ ->
            db.seed.read {
                // May must NOT claim the late bill: its Z-Bon closed on June 1.
                val mayProducts = repo.getBestSellers(mayStart, mayEnd, "EUR", trainingOnly = false)
                assertTrue(
                    mayProducts.topProductsByRevenue.isEmpty(),
                    "May must not claim products from a bill whose Z-Bon closed in June",
                )
                val mayCategories = repo.getCategoryPerformance(mayStart, mayEnd, "EUR", trainingOnly = false)
                assertTrue(mayCategories.categoryMetrics.isEmpty(), "and no category totals")

                // June owns the whole Z-Bon.
                val juneProducts = repo.getBestSellers(juneStart, juneEnd, "EUR", trainingOnly = false)
                val cola = juneProducts.topProductsByRevenue.single()
                assertEquals("Cola", cola.productName, "June owns the late bill's product line")
                assertEquals(2, cola.quantitySold, "two Cola order-item rows")
                assertMoney("24.00", cola.revenue, "product revenue = Σ finalPrice")

                val juneCategories = repo.getCategoryPerformance(juneStart, juneEnd, "EUR", trainingOnly = false)
                val drinks = juneCategories.categoryMetrics.single()
                assertEquals("Drinks", drinks.categoryName)
                assertMoney("24.00", drinks.totalRevenue, "category total = Σ finalPrice of its products")

                // Reconciliation: the catalog's product revenue equals the financial overview's gross for
                // the same window and attribution (payment total = 24.00).
                val overview = repo.getFinancialOverview(juneStart, juneEnd, "EUR", null, false)
                assertMoney(
                    overview.grossRevenue,
                    cola.revenue,
                    "catalog product revenue must reconcile with the overview gross for the same window",
                )
            }
        }

    @Test
    fun `getExtrasBreakdown sums quantity and priceDelta times quantity per option and attributes by Z-Bon`() =
        testDbApp(
            setupData = { scope ->
                db = scope
                seedCatalogFixture()
            },
        ) { _, _ ->
            db.seed.read {
                // Absent in May (booked to its Z-Bon's June close).
                val mayExtras = repo.getExtrasBreakdown(mayStart, mayEnd, "EUR", trainingOnly = false)
                assertTrue(mayExtras.isEmpty(), "extras attribute to the Z-Bon day, not the bill's May timestamp")

                val juneExtras = repo.getExtrasBreakdown(juneStart, juneEnd, "EUR", trainingOnly = false)
                assertEquals(2, juneExtras.size, "one row per option")

                val extraShot = juneExtras.single { it.optionName == "Extra shot" }
                assertEquals("Coffee", extraShot.groupName)
                assertEquals(5L, extraShot.timesChosen, "Σ quantity = 2 + 3")
                assertMoney("7.50", extraShot.addedRevenue, "Σ(priceDelta × quantity) = 1.50*2 + 1.50*3")

                val oatMilk = juneExtras.single { it.optionName == "Oat milk" }
                assertEquals(1L, oatMilk.timesChosen)
                assertMoney("0.80", oatMilk.addedRevenue, "Σ(priceDelta × quantity) = 0.80*1")
            }
        }

    /**
     * Legacy rows predate the snapshot columns: optionNameSnapshot = "" and groupNameSnapshot = null,
     * but they still carry product_extras_id. The breakdown must fall back to the live ProductExtras
     * name so those rows don't collapse into a blank-named bucket, and a legacy row must MERGE with a
     * snapshotted row of the same option into one line with the combined revenue.
     */
    @Test
    fun `legacy rows with empty snapshot fall back to the live extra name and merge with snapshotted rows`() =
        testDbApp(
            setupData = { scope ->
                db = scope

                val category = db.seed.category(name = "Drinks")
                val cola =
                    db.seed.product(
                        categoryId = category.id,
                        name = "Cola",
                        productNumber = "CAT-LEG",
                        price = "12.0000",
                    )
                val vat = db.seed.defaultVatRates()[0]
                val tws = db.seed.tableWithSessionRef("CATLEG")
                run {
                    val session = tws.session
                    val syrup =
                        db.seed.row(
                            "product_extras",
                            "name" to "Vanilla syrup",
                            "price" to BigDecimal("0.5000"),
                            "is_active" to true,
                            "updated_at" to currentTimeStamp(),
                        )
                    // An OPEN bill (no Z-Bon) — attributed to "now", which is inside a wide window below.
                    val bill =
                        db.seed.billRow(
                            "employee_id" to session.employeeId,
                            "table_session" to session.id,
                            "bill_number" to "CAT-LEG-1",
                            "bill_amount" to BigDecimal("12.0000"),
                            "paid_amount" to BigDecimal("12.0000"),
                            "start_time" to currentTimeStamp(),
                            "end_time" to currentTimeStamp(),
                            "is_training" to false,
                        )
                    val item =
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
                    // Legacy row: empty snapshot (defaults), only product_extras_id set.
                    db.seed.row(
                        "item_extras",
                        "order_item_id" to item.id,
                        "product_extras_id" to syrup.id,
                        "quantity" to 2,
                        "price_delta_snapshot" to BigDecimal("0.5000"),
                    )
                    // Snapshotted row for the SAME option (name matches the live extra).
                    db.seed.row(
                        "item_extras",
                        "order_item_id" to item.id,
                        "product_extras_id" to syrup.id,
                        "option_name_snapshot" to "Vanilla syrup",
                        "quantity" to 1,
                        "price_delta_snapshot" to BigDecimal("0.5000"),
                    )
                }
            },
        ) { _, _ ->
            db.seed.read {
                val wide =
                    repo.getExtrasBreakdown(
                        LocalDate(2020, 1, 1).atTime(0, 0, 0),
                        LocalDate(2100, 1, 1).atTime(0, 0, 0),
                        "EUR",
                        trainingOnly = false,
                    )
                val syrup = wide.single()
                assertEquals(
                    "Vanilla syrup",
                    syrup.optionName,
                    "legacy empty snapshot resolves to the live name and merges with the snapshotted row",
                )
                assertEquals(3L, syrup.timesChosen, "legacy 2 + snapshotted 1")
                assertMoney("1.50", syrup.addedRevenue, "Σ(0.50 × 2) + Σ(0.50 × 1)")
            }
        }
}
