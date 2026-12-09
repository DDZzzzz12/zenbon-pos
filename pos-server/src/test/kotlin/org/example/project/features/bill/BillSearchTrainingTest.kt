package org.example.project.features.bill

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.datetime.LocalDate
import kotlinx.datetime.atTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.sales.BillRow
import org.example.project.testutils.seed.sales.historicBill
import org.example.project.testutils.seed.sales.sessionOwner
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * emu20 NOTE-t: the Z-Bon receipt list (`/bills/search` by window) omitted the closing's training
 * receipts while `bill.zbon_id` and DSFinV-K carried them. A receipt LIST shows every signed Beleg,
 * so the list asks with `includeTraining=true` and gets them flagged; every other caller keeps the
 * default and still never sees a Schulungsbeleg.
 */
@Tag("testdb")
@DisplayName("Bill search: training receipts only on request, and flagged")
class BillSearchTrainingTest {
    private val closedAt = LocalDate(2026, 10, 3).atTime(12, 0, 0)

    /** On TestDb (step 5 S4e): the two closed bills are historic rows with a fixed close time (the row builder). */
    private fun TestDbScope.seedBills() {
        seed.admin()
        val tws = seed.tableWithSession("TRN")
        val owner = seed.sessionOwner(tws.sessionId)
        listOf("REAL-1" to false, "TRAIN-1" to true).forEach { (number, training) ->
            seed.historicBill(BillRow(owner, tws.sessionId, number, "7.4000", "7.4000", closedAt, closedAt, training = training))
        }
    }

    private fun numbersAndFlags(body: String): Map<String, Boolean> =
        Json.parseToJsonElement(body).jsonArray.associate {
            val bill = it.jsonObject
            bill.getValue("billNumber").jsonPrimitive.content to (bill["isTraining"]?.jsonPrimitive?.boolean ?: false)
        }

    @Test
    fun `by default a training receipt is not listed`() =
        testDbApp(setupData = { it.seedBills() }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val response = client.get("/api/v1/bills/search?includeDeleted=true") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(mapOf("REAL-1" to false), numbersAndFlags(response.bodyAsText()))
        }

    @Test
    fun `with includeTraining the training receipt is listed and flagged`() =
        testDbApp(setupData = { it.seedBills() }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val response = client.get("/api/v1/bills/search?includeDeleted=true&includeTraining=true") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(mapOf("REAL-1" to false, "TRAIN-1" to true), numbersAndFlags(response.bodyAsText()))
        }
}
