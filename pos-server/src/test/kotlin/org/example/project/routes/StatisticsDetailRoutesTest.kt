package org.example.project.routes

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.datetime.LocalDate
import kotlinx.datetime.atTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.example.project.core.domain.enums.bill.PaymentStatus
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.promotion.DiscountType
import org.example.project.core.domain.enums.promotion.PromotionScope
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.platform.billRow
import org.example.project.testutils.seed.platform.row
import org.example.project.testutils.seed.platform.tableWithSessionRef
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * HTTP contract of the statistics endpoints `sales/trends`, `sales/by-table/{tableId}/sessions`, `financial`,
 * `catalog` and `promotions`, over one seeded sale: two Cola at 4.50, a bill-wide 1.00 promotion, 8.00 paid in cash,
 * closed 2026-06-10 at 12:00 (no Z-Bon, so the bill's own end time attributes it).
 */
@Tag("testdb")
class StatisticsDetailRoutesTest {
    private val window = "start_date=2026-06-01T00:00:00&end_date=2026-06-30T23:59:59"
    private val emptyWindow = "start_date=2026-01-01T00:00:00&end_date=2026-01-31T23:59:59"

    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    /** Seeds the one sale; returns the table's id. */
    private fun TestDbScope.seedSale(): Long {
        seed.shop()
        val admin = seed.admin()
        seed.cashier()
        val category = seed.category(name = "Drinks")
        val cola = seed.product(categoryId = category.id, name = "Cola", productNumber = "STAT-COLA", price = "4.5000")
        val vat = seed.defaultVatRates()[0]
        val cash = seed.paymentType(name = "Cash")
        val tws = seed.tableWithSessionRef("STAT")
        val at = LocalDate(2026, 6, 10).atTime(12, 0, 0)
        val bill =
            seed.billRow(
                "employee_id" to tws.session.employeeId,
                "table_session" to tws.session.id,
                "bill_number" to "STAT-1",
                "bill_amount" to BigDecimal("9.0000"),
                "promotion_amount" to BigDecimal("1.0000"),
                "paid_amount" to BigDecimal("8.0000"),
                "start_time" to at,
                "end_time" to at,
                "is_training" to false,
            )
        seed.row(
            "payment",
            "bill_id" to bill.id,
            "payment_type_id" to cash.id,
            "amount" to BigDecimal("8.0000"),
            "payment_status" to PaymentStatus.COMPLETED,
            "payment_time" to at,
            "currency" to "EUR",
        )
        seed.row(
            "bill_vat_detail",
            "bill_id" to bill.id,
            "vat_id" to vat,
            "net_amount" to BigDecimal("6.7227"),
            "vat_amount" to BigDecimal("1.2773"),
            "total_amount" to BigDecimal("8.0000"),
        )
        repeat(2) {
            seed.row(
                "t_order_item",
                "table_session_id" to tws.session.id,
                "bill_id" to bill.id,
                "product_id" to cola.id,
                "unit_price" to BigDecimal("4.5000"),
                "final_price" to BigDecimal("4.5000"),
                "item_status" to ItemStatus.PAID,
                "vat_id" to vat,
                "take_away" to false,
            )
        }
        val promotionId =
            seed
                .row(
                    "promotion",
                    "name" to "Abendrabatt",
                    "discount_type" to DiscountType.FIXED_AMOUNT,
                    "discount_value" to BigDecimal("1.0000"),
                    "scope" to PromotionScope.BILL_WIDE,
                    "valid_from" to at,
                    "created_by" to admin.id,
                    "created_at" to at,
                ).id
        seed.row(
            "bill_promotion",
            "bill_id" to bill.id,
            "promotion_id" to promotionId,
            "deducted_amount" to BigDecimal("1.0000"),
            "applied_by" to admin.id,
            "applied_at" to at,
        )
        return tws.table.id
    }

    @Test
    fun `trends carry the day, the hour and the weekday of the sale`() =
        testDbApp(setupData = { it.seedSale() }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)

            val res = client.get("/api/statistics/sales/trends?$window") { bearerAuth(token) }

            assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
            val body = obj(res.bodyAsText())
            // The trend sums the overview's headline totalRevenue (paid less employee tips), the figure the analytics
            // screen shows above these charts (rt77; StatisticsRepositoryContract pins the same).
            val overview = obj(client.get("/api/statistics/sales/overview?$window") { bearerAuth(token) }.bodyAsText())
            val takings = overview.getValue("totalRevenue").jsonPrimitive.content
            assertEquals(
                takings,
                body
                    .getValue("dailyRevenue")
                    .jsonObject
                    .getValue("2026-06-10")
                    .jsonPrimitive.content,
            )
            assertEquals(
                1,
                body
                    .getValue("dailyTransactionCounts")
                    .jsonObject
                    .getValue("2026-06-10")
                    .jsonPrimitive.int,
            )
            val hourly = body.getValue("hourlyRevenue").jsonObject
            assertEquals(24, hourly.size)
            assertEquals(takings, hourly.getValue("12").jsonPrimitive.content)
            assertEquals("0.00", hourly.getValue("13").jsonPrimitive.content)
            // 2026-06-10 is a Wednesday.
            assertEquals(
                takings,
                body
                    .getValue("weeklyPattern")
                    .jsonObject
                    .getValue("WEDNESDAY")
                    .jsonPrimitive.content,
            )
            assertEquals("EUR", body.getValue("currency").jsonPrimitive.content)
        }

    @Test
    fun `a window without sales gives an all-zero trend, not an error`() =
        testDbApp(setupData = { it.seedSale() }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val res = client.get("/api/statistics/sales/trends?$emptyWindow") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
            assertEquals(
                0,
                obj(res.bodyAsText())
                    .getValue("dailyTransactionCounts")
                    .jsonObject.values
                    .sumOf { it.jsonPrimitive.int },
            )
        }

    @Test
    fun `the table's sessions list the session with its revenue and bill`() {
        var tableId = 0L
        testDbApp(setupData = { tableId = it.seedSale() }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)

            val res = client.get("/api/statistics/sales/by-table/$tableId/sessions?$window") { bearerAuth(token) }

            assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
            val sessions = obj(res.bodyAsText()).getValue("sessions").jsonArray.map { it.jsonObject }
            assertEquals(1, sessions.size, res.bodyAsText())
            assertEquals(
                "8.00",
                sessions
                    .single()
                    .getValue("revenue")
                    .jsonPrimitive.content,
            )
            assertEquals(
                1,
                sessions
                    .single()
                    .getValue("billCount")
                    .jsonPrimitive.int,
            )
            assertEquals(
                1,
                sessions
                    .single()
                    .getValue("bills")
                    .jsonArray.size,
            )

            val other = client.get("/api/statistics/sales/by-table/987654/sessions?$window") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, other.status, other.bodyAsText())
            assertEquals(0, obj(other.bodyAsText()).getValue("sessions").jsonArray.size)

            assertEquals(HttpStatusCode.BadRequest, client.get("/api/statistics/sales/by-table/abc/sessions?$window") { bearerAuth(token) }.status)
        }
    }

    @Test
    fun `financial reports the gross takings and the payment method`() =
        testDbApp(setupData = { it.seedSale() }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)

            val res = client.get("/api/statistics/financial?$window") { bearerAuth(token) }

            assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
            val body = obj(res.bodyAsText())
            assertEquals("8.00", body.getValue("grossRevenue").jsonPrimitive.content)
            assertEquals("EUR", body.getValue("currency").jsonPrimitive.content)
            val cash =
                body
                    .getValue("paymentMethodBreakdown")
                    .jsonObject.values
                    .single()
                    .jsonObject
            assertEquals("Cash", cash.getValue("paymentMethod").jsonPrimitive.content)
            assertTrue(body.getValue("vatBreakdown").jsonObject.isNotEmpty(), res.bodyAsText())
        }

    @Test
    fun `catalog reports what sold by product and category`() =
        testDbApp(setupData = { it.seedSale() }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)

            val res = client.get("/api/statistics/catalog?$window") { bearerAuth(token) }

            assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
            val body = obj(res.bodyAsText())
            val cola =
                body
                    .getValue("bestSellers")
                    .jsonObject
                    .getValue("topProductsByQuantity")
                    .jsonArray
                    .single()
                    .jsonObject
            assertEquals("Cola", cola.getValue("productName").jsonPrimitive.content)
            assertEquals(2L, cola.getValue("quantitySold").jsonPrimitive.long)
            assertEquals("9.00", cola.getValue("revenue").jsonPrimitive.content)
            val drinks =
                body
                    .getValue("categories")
                    .jsonObject
                    .getValue("categoryMetrics")
                    .jsonArray
                    .single()
                    .jsonObject
            assertEquals("Drinks", drinks.getValue("categoryName").jsonPrimitive.content)
            assertEquals("9.00", drinks.getValue("totalRevenue").jsonPrimitive.content)
        }

    @Test
    fun `promotions report how often each was applied and what it deducted`() =
        testDbApp(setupData = { it.seedSale() }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)

            val res = client.get("/api/statistics/promotions?$window") { bearerAuth(token) }

            assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
            val body = obj(res.bodyAsText())
            assertEquals(0, BigDecimal("1.00").compareTo(BigDecimal(body.getValue("totalDeducted").jsonPrimitive.content)))
            val promotion =
                body
                    .getValue("promotions")
                    .jsonArray
                    .single()
                    .jsonObject
            assertEquals("Abendrabatt", promotion.getValue("name").jsonPrimitive.content)
            assertEquals(1L, promotion.getValue("timesApplied").jsonPrimitive.long)
            assertEquals(0, BigDecimal("1.00").compareTo(BigDecimal(promotion.getValue("totalDeducted").jsonPrimitive.content)))
        }

    @Test
    fun `all five refuse a missing or malformed window with 400`() =
        testDbApp(setupData = { it.seedSale() }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            listOf(
                "/api/statistics/sales/trends",
                "/api/statistics/sales/by-table/1/sessions",
                "/api/statistics/financial",
                "/api/statistics/catalog",
                "/api/statistics/promotions",
            ).forEach { path ->
                assertEquals(HttpStatusCode.BadRequest, client.get(path) { bearerAuth(token) }.status, "$path without dates")
                assertEquals(
                    HttpStatusCode.BadRequest,
                    client.get("$path?start_date=bad&end_date=2026-06-30T23:59:59") { bearerAuth(token) }.status,
                    "$path with a malformed date",
                )
            }
        }

    @Test
    fun `no token is 401 and a cashier asking for another employee or training data is 403`() =
        testDbApp(setupData = { it.seedSale() }) { client, db ->
            val cashier = TestAuthHelper.loginAsCashier(client)
            val someone = db.seed.employeeByUsername("admin").id
            listOf(
                "/api/statistics/sales/trends",
                "/api/statistics/sales/by-table/1/sessions",
                "/api/statistics/financial",
                "/api/statistics/catalog",
                "/api/statistics/promotions",
            ).forEach { path ->
                assertEquals(HttpStatusCode.Unauthorized, client.get("$path?$window").status, "$path anonymous")
                assertEquals(HttpStatusCode.OK, client.get("$path?$window") { bearerAuth(cashier) }.status, "$path own figures")
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.get("$path?$window&employee_id=$someone") { bearerAuth(cashier) }.status,
                    "$path employee filter",
                )
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.get("$path?$window&training_only=true") { bearerAuth(cashier) }.status,
                    "$path training data",
                )
            }
        }
}
