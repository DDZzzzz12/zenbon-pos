package org.example.project.features.statistics

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.atTime
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.promotion.DiscountType
import org.example.project.core.domain.enums.promotion.PromotionScope
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.product.domain.models.ProductRecord
import org.example.project.features.statistics.data.service.StatisticsServiceImpl
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.platform.RowRef
import org.example.project.testutils.seed.platform.billRow
import org.example.project.testutils.seed.platform.row
import org.example.project.testutils.seed.platform.statisticsRepository
import org.example.project.testutils.seed.platform.tableWithSessionRef
import org.example.project.testutils.seed.platform.zBonRef
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Pins the previous-window comparison contract of [StatisticsServiceImpl.getCatalogBreakdown] and
 * [StatisticsServiceImpl.getPromotionBreakdown]:
 *
 * - compare off (compareGranularity = null) -> every growthRate / delta field is null, never the
 *   repository's hardcoded "0.00" placeholder;
 * - a complete past WEEK window compares to the whole previous week (fixed 7-day shift) with
 *   hand-computed delta percents;
 * - a row with no previous-window baseline gets null, not a fabricated zero;
 * - promotions present in both windows get per-row prior-period deltas, absent ones stay null.
 *
 * Z-Bon attribution mirrors the sibling attribution tests: a bill is counted in the window its
 * Z-Bon CLOSED in, so each fixture window gets its own Z-Bon whose endTime sits inside it.
 */
@Tag("testdb")
@DisplayName("Statistics service previous-window comparison")
class StatisticsCompareServiceTest {
    private lateinit var db: TestDbScope

    private val service by lazy {
        StatisticsServiceImpl(
            statisticsRepository = db.statisticsRepository(),
            configManager = currencyConfigProxy(),
            employeeRepository = db.seed.repository(),
            tx = db.engine.transactor,
        )
    }

    private var adminId: String = ""

    // Complete past weeks (today is 2026-08-01, so neither window reaches into the current one).
    private val currentStart = LocalDate(2026, 6, 1).atTime(0, 0, 0)
    private val currentEnd = LocalDate(2026, 6, 7).atTime(23, 59, 59)
    private val previousStart = LocalDate(2026, 5, 25).atTime(0, 0, 0)
    private val previousEnd = LocalDate(2026, 5, 31).atTime(23, 59, 59)
    private val previousZbonEnd = LocalDate(2026, 5, 31).atTime(22, 0, 0)
    private val currentZbonEnd = LocalDate(2026, 6, 7).atTime(22, 0, 0)

    private fun currencyConfigProxy(): IShopConfigurationManager {
        @Suppress("UNCHECKED_CAST")
        return Proxy.newProxyInstance(
            IShopConfigurationManager::class.java.classLoader,
            arrayOf(IShopConfigurationManager::class.java),
        ) { _, method, _ ->
            if (method.name == "getDefaultCurrency") return@newProxyInstance "EUR"
            throw NotImplementedError("Stub: ${method.name} should not be called in compare tests")
        } as IShopConfigurationManager
    }

    private fun seedCompareFixture() {
        val admin = db.seed.admin()
        adminId = admin.id.toString()
        val shop = db.seed.shop()
        val drinks = db.seed.category(name = "Drinks")
        val cola =
            db.seed.product(
                categoryId = drinks.id,
                name = "Cola",
                productNumber = "CMP-COLA",
                price = "12.0000",
            )
        val fanta =
            db.seed.product(
                categoryId = drinks.id,
                name = "Fanta",
                productNumber = "CMP-FANTA",
                price = "8.0000",
            )
        val vat = db.seed.defaultVatRates()[0]

        val happyHourId =
            run {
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
            }
        val freeDrinkId =
            run {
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
            }

        val prevZbon = db.seed.zBonRef(shop, admin, previousStart, previousZbonEnd, nummer = 1L)
        val curZbon = db.seed.zBonRef(shop, admin, currentStart, currentZbonEnd, nummer = 2L)

        seedWindow(
            admin = admin,
            zbon = prevZbon,
            billNumber = "CMP-PREV",
            billAmount = BigDecimal("12.0000"),
            colaQty = 1,
            fantaQty = 0,
            happyHourApps = 1,
            freeDrinkApps = 0,
            vat = vat,
            cola = cola,
            fanta = fanta,
            happyHourId = happyHourId,
            freeDrinkId = freeDrinkId,
            billTime = LocalDate(2026, 5, 31).atTime(18, 0, 0),
        )
        seedWindow(
            admin = admin,
            zbon = curZbon,
            billNumber = "CMP-CURR",
            billAmount = BigDecimal("32.0000"),
            colaQty = 2,
            fantaQty = 1,
            happyHourApps = 2,
            freeDrinkApps = 1,
            vat = vat,
            cola = cola,
            fanta = fanta,
            happyHourId = happyHourId,
            freeDrinkId = freeDrinkId,
            billTime = LocalDate(2026, 6, 7).atTime(18, 0, 0),
        )
    }

    private fun seedWindow(
        admin: EmployeeRecord,
        zbon: RowRef,
        billNumber: String,
        billAmount: BigDecimal,
        colaQty: Int,
        fantaQty: Int,
        happyHourApps: Int,
        freeDrinkApps: Int,
        vat: String,
        cola: ProductRecord,
        fanta: ProductRecord,
        happyHourId: Long,
        freeDrinkId: Long,
        billTime: LocalDateTime,
    ) {
        val tws = db.seed.tableWithSessionRef(billNumber)
        run {
            val session = tws.session
            val bill =
                db.seed.billRow(
                    "employee_id" to session.employeeId,
                    "table_session" to session.id,
                    "bill_number" to billNumber,
                    "bill_amount" to billAmount,
                    "paid_amount" to billAmount,
                    "start_time" to billTime,
                    "end_time" to billTime,
                    "is_training" to false,
                    "zbon_id" to zbon.id,
                )
            repeat(colaQty) {
                db.seed.row(
                    "t_order_item",
                    "table_session_id" to session.id,
                    "bill_id" to bill.id,
                    "product_id" to cola.id,
                    "unit_price" to cola.price,
                    "final_price" to cola.price,
                    "item_status" to ItemStatus.PAID,
                    "vat_id" to vat,
                    "take_away" to false,
                )
            }
            repeat(fantaQty) {
                db.seed.row(
                    "t_order_item",
                    "table_session_id" to session.id,
                    "bill_id" to bill.id,
                    "product_id" to fanta.id,
                    "unit_price" to fanta.price,
                    "final_price" to fanta.price,
                    "item_status" to ItemStatus.PAID,
                    "vat_id" to vat,
                    "take_away" to false,
                )
            }
            repeat(happyHourApps) {
                db.seed.row(
                    "bill_promotion",
                    "bill_id" to bill.id,
                    "promotion_id" to happyHourId,
                    "deducted_amount" to BigDecimal("4.0000"),
                    "applied_by" to admin.id,
                    "applied_at" to billTime,
                )
            }
            repeat(freeDrinkApps) {
                db.seed.row(
                    "bill_promotion",
                    "bill_id" to bill.id,
                    "promotion_id" to freeDrinkId,
                    "deducted_amount" to BigDecimal("3.5000"),
                    "applied_by" to admin.id,
                    "applied_at" to billTime,
                )
            }
        }
    }

    @Test
    fun `compare off returns null growth and delta fields instead of hardcoded placeholders`() =
        testDbApp(
            setupData = { scope ->
                db = scope
                seedCompareFixture()
            },
        ) { _, _ ->
            val catalog =
                service.getCatalogBreakdown(
                    currentStart,
                    currentEnd,
                    adminId,
                    filterEmployeeId = null,
                    trainingOnly = false,
                    compareGranularity = null,
                )
            catalog.bestSellers.topProductsByRevenue.forEach {
                assertNull(it.growthRate, "product ${it.productName} growth must be null with compare off")
            }
            catalog.bestSellers.topProductsByQuantity.forEach {
                assertNull(it.growthRate, "product ${it.productName} quantity-list growth must be null with compare off")
            }
            catalog.categories.categoryMetrics.forEach {
                assertNull(it.growthRate, "category ${it.categoryName} growth must be null with compare off")
            }

            val promotions =
                service.getPromotionBreakdown(
                    currentStart,
                    currentEnd,
                    adminId,
                    filterEmployeeId = null,
                    trainingOnly = false,
                    compareGranularity = null,
                )
            promotions.promotions.forEach {
                assertNull(it.timesAppliedDeltaPercent, "promotion ${it.name} times delta must be null with compare off")
                assertNull(it.totalDeductedDeltaPercent, "promotion ${it.name} deducted delta must be null with compare off")
            }
        }

    @Test
    fun `WEEK compare on a complete past window attaches hand-computed growth deltas`() =
        testDbApp(
            setupData = { scope ->
                db = scope
                seedCompareFixture()
            },
        ) { _, _ ->
            val catalog =
                service.getCatalogBreakdown(
                    currentStart,
                    currentEnd,
                    adminId,
                    filterEmployeeId = null,
                    trainingOnly = false,
                    compareGranularity = "WEEK",
                )

            val cola = catalog.bestSellers.topProductsByRevenue.single { it.productName == "Cola" }
            assertEquals("100.00", cola.growthRate, "Cola 24.00 vs previous 12.00")

            val drinks = catalog.categories.categoryMetrics.single { it.categoryName == "Drinks" }
            assertEquals("166.67", drinks.growthRate, "Drinks 32.00 vs previous 12.00")

            catalog.bestSellers.topProductsByQuantity.forEach {
                assertNull(it.growthRate, "quantity list has no baseline merge and must stay null")
            }
        }

    @Test
    fun `product without a previous-window baseline gets null growth not a fabricated zero`() =
        testDbApp(
            setupData = { scope ->
                db = scope
                seedCompareFixture()
            },
        ) { _, _ ->
            val catalog =
                service.getCatalogBreakdown(
                    currentStart,
                    currentEnd,
                    adminId,
                    filterEmployeeId = null,
                    trainingOnly = false,
                    compareGranularity = "WEEK",
                )

            val fanta = catalog.bestSellers.topProductsByRevenue.single { it.productName == "Fanta" }
            assertNull(fanta.growthRate, "Fanta has no previous-window row -> null, never 0.00")
        }

    @Test
    fun `promotions present in both windows get prior-period deltas and absent ones stay null`() =
        testDbApp(
            setupData = { scope ->
                db = scope
                seedCompareFixture()
            },
        ) { _, _ ->
            val result =
                service.getPromotionBreakdown(
                    currentStart,
                    currentEnd,
                    adminId,
                    filterEmployeeId = null,
                    trainingOnly = false,
                    compareGranularity = "WEEK",
                )

            val happyHour = result.promotions.single { it.name == "Happy Hour -20%" }
            assertEquals("100.00", happyHour.timesAppliedDeltaPercent, "2 applications vs previous 1")
            assertEquals("100.00", happyHour.totalDeductedDeltaPercent, "8.00 vs previous 4.00")

            val freeDrink = result.promotions.single { it.name == "Free drink" }
            assertNull(freeDrink.timesAppliedDeltaPercent, "no previous-window row -> null")
            assertNull(freeDrink.totalDeductedDeltaPercent, "no previous-window row -> null")
        }
}
