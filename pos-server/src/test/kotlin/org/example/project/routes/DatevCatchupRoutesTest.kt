package org.example.project.routes

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.FiscalRows
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.accounting.datevSetting
import org.example.project.testutils.seed.firstShop
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * HTTP contract of `GET /api/v1/datev/export/catchup/preview` and `POST /api/v1/datev/export/catchup`.
 *
 * The export folder is a temp directory the test owns; nothing is written outside it.
 */
@Tag("testdb")
class DatevCatchupRoutesTest {
    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private fun TestDbScope.setUp(exportPath: String) {
        seed.shop()
        seed.admin()
        seed.manager()
        seed.cashier()
        seed.datevSetting(
            seed.firstShop().shopId,
            ConfigKey.DATEV_XML_CONFIG,
            buildJsonObject {
                put("enabled", true)
                put("kassenName", "Kasse")
                put("exportPath", exportPath)
                put("consultantNumber", "12345")
                put("clientNumber", "67890")
                put("datevExportCadence", "MONTHLY")
            },
        )
    }

    /** One exportable, signed Kassenbuch entry dated inside the last completed month, which is what the bootstrap catch-up exports. */
    private fun TestDbScope.entryInLastMonth() {
        val shopId = seed.firstShop().shopId
        val fiscal = FiscalRows(seed.rows)
        val day =
            java.time.LocalDate
                .now()
                .withDayOfMonth(1)
                .minusMonths(1)
                .plusDays(9)
        val header =
            fiscal.kassenbuchHeader(
                shopId = shopId,
                cashBookId = seed.fiscalBook(shopId).id,
                employeeId = seed.employeeByUsername("admin").id,
                entryType = KassenbuchEntryType.CASH_SALE,
                belegNr = "CU-0001",
                belegDatum = "%02d.%02d.%d".format(day.dayOfMonth, day.monthValue, day.year),
                belegtext = "Catch-up entry",
                totalAmount = BigDecimal("10.0000"),
                currentBalance = BigDecimal("10.0000"),
                createdAt = LocalDateTime(day.year, day.monthValue, day.dayOfMonth, 12, 0),
                waehrung = "EUR",
                tseSigningStatus = TseSigningStatus.SIGNED,
                isLocked = false,
            )
        fiscal.kassenbuchLineItem(headerId = header, lineNumber = 0, vorzBetrag = BigDecimal("10.00"), subBalance = BigDecimal("10.0000"), ustSatz = "19")
    }

    @Test
    fun `preview of a never-exported book names the last completed month, MANUAL names nothing`() =
        testDbApp(setupData = { it.setUp("") }) { client, _ ->
            val token = TestAuthHelper.loginAsManager(client)

            val monthly = client.get("/api/v1/datev/export/catchup/preview?type=KASSENBUCH&cadence=MONTHLY") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, monthly.status, monthly.bodyAsText())
            val periods = obj(monthly.bodyAsText()).getValue("periods").jsonArray.map { it.jsonObject }
            assertEquals(1, periods.size, "the bootstrap offers exactly the last completed month")
            // A whole calendar month: starts on the 1st, ends exclusively on the 1st of the next.
            assertTrue(
                periods
                    .single()
                    .getValue("periodStart")
                    .jsonPrimitive.content
                    .contains("-01T00:00"),
            )
            assertTrue(
                periods
                    .single()
                    .getValue("periodEnd")
                    .jsonPrimitive.content
                    .contains("-01T00:00"),
            )

            val manual = client.get("/api/v1/datev/export/catchup/preview?type=AP_LEDGER&cadence=MANUAL") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, manual.status)
            assertEquals(0, obj(manual.bodyAsText()).getValue("periods").jsonArray.size)
        }

    @Test
    fun `preview refuses a missing or unknown parameter and the types that have no schedule with 400`() =
        testDbApp(setupData = { it.setUp("") }) { client, _ ->
            val token = TestAuthHelper.loginAsManager(client)
            val base = "/api/v1/datev/export/catchup/preview"
            assertEquals(HttpStatusCode.BadRequest, client.get("$base?cadence=MONTHLY") { bearerAuth(token) }.status)
            assertEquals(HttpStatusCode.BadRequest, client.get("$base?type=KASSENBUCH") { bearerAuth(token) }.status)
            assertEquals(HttpStatusCode.BadRequest, client.get("$base?type=NOPE&cadence=MONTHLY") { bearerAuth(token) }.status)
            assertEquals(HttpStatusCode.BadRequest, client.get("$base?type=KASSENBUCH&cadence=DAILY") { bearerAuth(token) }.status)
            val notSchedulable = client.get("$base?type=BUCHUNGSSTAPEL_MIT_BELEGEN&cadence=MONTHLY") { bearerAuth(token) }
            assertEquals(HttpStatusCode.BadRequest, notSchedulable.status)
            assertTrue(notSchedulable.bodyAsText().contains("DATEV_EXPORT_TYPE_NOT_SCHEDULABLE"), notSchedulable.bodyAsText())
        }

    @Test
    fun `catch-up exports the missing month into the configured folder, logs it and finds nothing left the second time`() {
        val folder = Files.createTempDirectory("datev-catchup").toFile()
        try {
            testDbApp(setupData = {
                it.setUp(folder.absolutePath)
                it.entryInLastMonth()
            }) { client, _ ->
                val token = TestAuthHelper.loginAsManager(client)

                val first = client.post("/api/v1/datev/export/catchup?type=KASSENBUCH&cadence=MONTHLY") { bearerAuth(token) }

                assertEquals(HttpStatusCode.OK, first.status, first.bodyAsText())
                val body = obj(first.bodyAsText())
                assertEquals(1, body.getValue("exported").jsonArray.size, first.bodyAsText())
                assertEquals(0, body.getValue("failed").jsonArray.size, first.bodyAsText())
                assertTrue(
                    folder.walkTopDown().any { it.isFile },
                    "the export file must land in the configured folder: ${folder.walkTopDown().toList()}",
                )

                val second = client.post("/api/v1/datev/export/catchup?type=KASSENBUCH&cadence=MONTHLY") { bearerAuth(token) }
                assertEquals(HttpStatusCode.OK, second.status)
                assertEquals(0, obj(second.bodyAsText()).getValue("exported").jsonArray.size, "the same period is not exported twice")

                val preview = client.get("/api/v1/datev/export/catchup/preview?type=KASSENBUCH&cadence=MONTHLY") { bearerAuth(token) }
                assertEquals(0, obj(preview.bodyAsText()).getValue("periods").jsonArray.size)
            }
        } finally {
            folder.deleteRecursively()
        }
    }

    @Test
    fun `catch-up without a configured export folder reports the period as failed instead of failing the request`() =
        testDbApp(setupData = { it.setUp("") }) { client, _ ->
            val token = TestAuthHelper.loginAsManager(client)

            val res = client.post("/api/v1/datev/export/catchup?type=KASSENBUCH&cadence=MONTHLY") { bearerAuth(token) }

            assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
            val body = obj(res.bodyAsText())
            assertEquals(0, body.getValue("exported").jsonArray.size)
            val failed = body.getValue("failed").jsonArray.map { it.jsonObject }
            assertEquals(1, failed.size)
            assertTrue(
                failed
                    .single()
                    .getValue("error")
                    .jsonPrimitive.content
                    .isNotBlank(),
            )
        }

    @Test
    fun `catch-up refuses bad parameters with 400`() =
        testDbApp(setupData = { it.setUp("") }) { client, _ ->
            val token = TestAuthHelper.loginAsManager(client)
            val base = "/api/v1/datev/export/catchup"
            assertEquals(HttpStatusCode.BadRequest, client.post("$base?cadence=MONTHLY") { bearerAuth(token) }.status)
            assertEquals(HttpStatusCode.BadRequest, client.post("$base?type=KASSENBUCH") { bearerAuth(token) }.status)
            assertEquals(HttpStatusCode.BadRequest, client.post("$base?type=AR_LEDGER&cadence=MONTHLY") { bearerAuth(token) }.status)
        }

    @Test
    fun `both catch-up endpoints need the manager capability`() =
        testDbApp(setupData = { it.setUp("") }) { client, _ ->
            val preview = "/api/v1/datev/export/catchup/preview?type=KASSENBUCH&cadence=MONTHLY"
            val run = "/api/v1/datev/export/catchup?type=KASSENBUCH&cadence=MONTHLY"
            assertEquals(HttpStatusCode.Unauthorized, client.get(preview).status)
            assertEquals(HttpStatusCode.Unauthorized, client.post(run).status)
            val cashier = TestAuthHelper.loginAsCashier(client)
            assertEquals(HttpStatusCode.Forbidden, client.get(preview) { bearerAuth(cashier) }.status)
            assertEquals(HttpStatusCode.Forbidden, client.post(run) { bearerAuth(cashier) }.status)
        }
}
