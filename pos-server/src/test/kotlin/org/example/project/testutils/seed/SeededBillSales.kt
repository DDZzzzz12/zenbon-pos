package org.example.project.testutils.seed

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.enums.promotion.PromotionScope
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.testJson
import kotlin.test.assertEquals

/**
 * The sales of `BillPayloadScenarios` on [TestSeed], through the real routes on the till [deviceId]: a two-rate OWNER
 * sale with promotions in CHF, an EMPLOYEE-tip sale, a voucher sale, a training sale and a card sale to rebook; their
 * Storno and the rebook: the sales the fiscal goldens use, not the whole H2 helper (no `twoCashTendersSale`,
 * `fiveDigitSale`, `billOpenLine`, `get`, `signedProcessData` or `app` yet; a later slice adds what it moves). The
 * same business rows in the same order as the H2 helper; the shop setting goes through the configuration repository
 * (its contributors included) instead of a raw upsert. Every helper runs inside a
 * running test application whose till [deviceId] is a fiscal registered terminal.
 */
class SeededBillSales(
    private val seed: TestSeed,
    private val deviceId: String = "bill-payload-device",
) {
    /** A sale as the route returned it, with the employee who closed it. */
    class Sale(
        val closer: EmployeeRecord,
        val response: JsonObject,
    ) {
        val billId: Long get() = response["billId"]!!.jsonPrimitive.long
    }

    /** One line of a sale: its price, its rate (0 = 19 %, 1 = 7 %) and an optional item promotion of [itemPromotionPercent] %. */
    private data class Line(
        val price: String,
        val vatIndex: Int,
        val itemPromotionPercent: String? = null,
    )

    /** A seeded, open session ready to be billed; [itemPromotions] pairs each item promotion with its line. */
    private class Table(
        val sessionId: Long,
        val itemIds: List<Long>,
        val itemPromotions: List<Pair<Long, Long>>,
    )

    /** The two-rate OWNER sale in CHF: 20.00 @19 % with 10 % off, 10.70 @7 %, 5 % off the bill, tip 2.00. Call [resetCurrency] after. */
    suspend fun mixedSale(client: HttpClient): Sale {
        val closer = seed.admin(employeeNumber = "BSC_AMIX", username = "bsc_aMIX")
        setCurrency("CHF")
        val t = table("BSC_MIX", closer, listOf(Line("20.00", 0, itemPromotionPercent = "10"), Line("10.70", 1)))
        val billWide = seed.percentagePromotion("5 % off the bill", "5", PromotionScope.BILL_WIDE, null, closer.id)
        val cash = seed.paymentType("Bar MIX", isCash = true).id
        val card = seed.paymentType("EC MIX", isCash = false).id
        val promotions = t.itemPromotions.joinToString(",") { (promotion, item) -> """{"promotionId":$promotion,"orderItemId":$item}""" }
        val body =
            """{"tableSessionId":${t.sessionId},"orderItems":${t.itemIds},"billAmount":"30.70","tips":"2.00",""" +
                """"payments":[{"amount":"20.00","paymentTypeId":$cash},{"amount":"9.26","paymentTypeId":$card}],""" +
                """"promotions":[$promotions,{"promotionId":$billWide}]}"""
        return Sale(closer, createBill(client, closer, body))
    }

    /** The EMPLOYEE-tip sale: 15.00 @19 %, 4.50 @7 %, tip 1.50, cash 21.00. */
    suspend fun employeeTipSale(client: HttpClient): Sale {
        val closer = manager("EMP")
        val t = table("BSC_EMP", closer, listOf(Line("15.00", 0), Line("4.50", 1)))
        val cash = seed.paymentType("Bar EMP", isCash = true).id
        val body =
            """{"tableSessionId":${t.sessionId},"orderItems":${t.itemIds},"billAmount":"19.50","tips":"1.50",""" +
                """"payments":[{"amount":"21.00","paymentTypeId":$cash}]}"""
        return Sale(closer, createBill(client, closer, body))
    }

    /** The voucher sale: 25.00 @19 %, an external voucher redeems 10.00, cash 15.00. */
    suspend fun voucherSale(client: HttpClient): Sale {
        val closer = manager("VOU")
        val t = table("BSC_VOU", closer, listOf(Line("25.00", 0)))
        val voucher = seed.paymentType("Gutschein VOU", isCash = false, isVoucher = true).id
        val cash = seed.paymentType("Bar VOU", isCash = true).id
        val body =
            """{"tableSessionId":${t.sessionId},"orderItems":${t.itemIds},"billAmount":"25.00","tips":"0.00",""" +
                """"payments":[{"amount":"10.00","paymentTypeId":$voucher},{"amount":"15.00","paymentTypeId":$cash}],""" +
                """"voucherRedeem":[{"voucherNumber":"EXT-BSC-1","redeemedAmount":"10.00","voucherSource":"EXTERNAL"}]}"""
        return Sale(closer, createBill(client, closer, body))
    }

    /** The training sale: 12.00 @7 % by a training manager, card 12.00. */
    suspend fun trainingSale(client: HttpClient): Sale {
        val closer = manager("TRN", training = true)
        val t = table("BSC_TRN", closer, listOf(Line("12.00", 1)))
        val card = seed.paymentType("EC TRN", isCash = false).id
        val body =
            """{"tableSessionId":${t.sessionId},"orderItems":${t.itemIds},"billAmount":"12.00","tips":"0.00",""" +
                """"payments":[{"amount":"12.00","paymentTypeId":$card}]}"""
        return Sale(closer, createBill(client, closer, body))
    }

    /** The rebook's base sale: 23.00 @19 % by a manager (EMPLOYEE tip recipient), card 23.00, no tip. */
    suspend fun cardSale(client: HttpClient): Sale {
        val closer = manager("REB")
        val t = table("BSC_REB", closer, listOf(Line("23.00", 0)))
        val card = seed.paymentType("EC REB", isCash = false).id
        val body =
            """{"tableSessionId":${t.sessionId},"orderItems":${t.itemIds},"billAmount":"23.00","tips":"0.00",""" +
                """"payments":[{"amount":"23.00","paymentTypeId":$card}]}"""
        return Sale(closer, createBill(client, closer, body))
    }

    /** `DELETE /api/v1/bills/{id}` by the sale's closer (Storno with the default session restore); returns the response text. */
    suspend fun storno(
        client: HttpClient,
        sale: Sale,
    ): String {
        val response = client.delete("/api/v1/bills/${sale.billId}?reason=characterisation") { bearerAuth(token(client, sale.closer)) }
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.bodyAsText()
    }

    /** `POST /api/v1/bills/{id}/rebook` of [sale] by its closer to 24.50 cash with a tip of 1.50; returns the Neubuchung's JSON. */
    suspend fun rebookToCashWithTip(
        client: HttpClient,
        sale: Sale,
    ): JsonObject {
        val cash = seed.paymentType("Bar REB", isCash = true).id
        val response =
            client.post("/api/v1/bills/${sale.billId}/rebook") {
                bearerAuth(token(client, sale.closer))
                setBody(TextContent("""{"payments":[{"amount":"24.50","paymentTypeId":$cash}],"tips":"1.50"}""", ContentType.Application.Json))
            }
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return testJson.parseToJsonElement(response.bodyAsText()).jsonObject
    }

    /** Drops the shop's DEFAULT_CURRENCY again (back to EUR); `ShopConfigurationManager` caches it process-wide. */
    fun resetCurrency() = setCurrency(null)

    private fun manager(
        n: String,
        training: Boolean = false,
    ): EmployeeRecord = seed.manager(employeeNumber = "BSC_M$n", username = "bsc_m$n", trainingMode = training)

    /** A session on table [tableNumber] owned by [closer] (training as the closer is) with one item per [lines]. */
    private fun table(
        tableNumber: String,
        closer: EmployeeRecord,
        lines: List<Line>,
    ): Table {
        val vats = seed.defaultVatRates()
        val session = seed.tableWithSession(tableNumber, owner = closer.id, training = closer.trainingMode)
        val category = seed.category("BSC Cat $tableNumber")
        val promotions = mutableListOf<Pair<Long, Long>>()
        val ids =
            lines.mapIndexed { index, line ->
                val product = seed.product(category.id, "BSC $tableNumber $index", "BSC_${tableNumber}_$index", line.price)
                val item = seed.orderItem(session.sessionId, product.id, line.price, vats[line.vatIndex])
                line.itemPromotionPercent?.let { percent ->
                    promotions +=
                        seed.percentagePromotion("$percent % on $tableNumber $index", percent, PromotionScope.ITEM_SPECIFIC, product.id, closer.id) to item
                }
                item
            }
        return Table(session.sessionId, ids, promotions)
    }

    /** Sets DEFAULT_CURRENCY on the first shop (the one the config cache reads); null removes it from every shop, as the H2 helper did. */
    private fun setCurrency(currency: String?) {
        val shops = seed.read { seed.repository<org.example.project.features.setup.domain.repository.ShopInfoRepository>().findAll() }
        if (currency == null) {
            shops.forEach { seed.deleteSetting(it.shopId, ConfigKey.DEFAULT_CURRENCY) }
        } else {
            seed.setting(shops.minOf { it.shopId }, ConfigKey.DEFAULT_CURRENCY, JsonObject(mapOf("currency" to JsonPrimitive(currency))), "test")
        }
        runBlocking { ShopConfigurationManager.refreshConfiguration() }
    }

    private suspend fun token(
        client: HttpClient,
        employee: EmployeeRecord,
    ): String = TestAuthHelper.loginAs(client, employee.username, deviceId = deviceId)

    /** `POST /api/v1/bills` by [closer] with [body]; returns the response's JSON. */
    private suspend fun createBill(
        client: HttpClient,
        closer: EmployeeRecord,
        body: String,
    ): JsonObject {
        val response =
            client.post("/api/v1/bills") {
                bearerAuth(token(client, closer))
                setBody(TextContent(body, ContentType.Application.Json))
            }
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        return testJson.parseToJsonElement(response.bodyAsText()).jsonObject
    }
}
