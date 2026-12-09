package org.example.project.features.kassenbuch

import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.serialization.json.Json
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.fiscalRows
import org.example.project.testutils.seed.closing.header
import org.example.project.testutils.seed.kassenbuchEntry
import org.example.project.testutils.seed.nextBelegNr
import org.example.project.testutils.seed.terminal
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * A3's load-bearing guarantee: the drawer difference must land in the closing that CAUSED it.
 *
 * The whole ordering argument for A3 is that the count is booked BEFORE `createReport`, so the
 * closing's sweep picks the difference up. A difference entry that is otherwise perfect but
 * belongs to the *next* Z-Bon is still wrong — it attributes a shortfall to the wrong business
 * day, which is exactly what a Kassenprüfung reconstructs.
 *
 * The mutation this catches: call the cash-count AFTER createReport and this test goes RED.
 */
@DisplayName("A drawer difference booked before the Z-Bon is swept into that Z-Bon")
@Tag("testdb")
class CashCountSweptIntoZBonTest {
    private lateinit var db: TestDbScope

    /** Seeds a signing terminal on the default device id plus a fiscal till holding 100.00. */
    private fun seedTillWith100() {
        val employee = db.seed.admin()
        val shop = db.seed.shop()

        run {
            db.fiscalRows.terminal(clientId = "TERM-TEST-SWEEP", deviceId = "unknown")

            val bookId = db.seed.fiscalBook(shop.shopId).id
            db.seed.kassenbuchEntry(
                shopId = shop.shopId,
                employeeId = employee.id,
                headerData =
                    KassenbuchDto.KassenbuchData(
                        entryType = KassenbuchEntryType.CASH_DEPOSIT,
                        belegNr = db.seed.nextBelegNr(shop.shopId, bookId),
                        vorzBetrag = "100.00",
                        belegDatum = "01.08.2026",
                        belegtext = "Anfangsbestand",
                        cashBookId = bookId,
                    ),
                lineItemsData = listOf(KassenbuchDto.LineItemData(vorzBetrag = "100.00", ustSatz = null)),
            )
        }
    }

    @Test
    fun `the difference belongs to the closing that followed it`() =
        testDbApp(setupData = {
            db = it
            seedTillWith100()
        }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)

            val countResponse =
                client.post("/api/v1/kassenbuch/cash-count") {
                    bearerAuth(token)
                    setBody(
                        TextContent(
                            Json.encodeToString(
                                KassenbuchDto.CashCountRequestDto.serializer(),
                                KassenbuchDto.CashCountRequestDto(countedAmount = "130.00"),
                            ),
                            ContentType.Application.Json,
                        ),
                    )
                }
            assertEquals(HttpStatusCode.OK, countResponse.status, countResponse.bodyAsText())
            val entryId = assertNotNull(countResponse.body<KassenbuchDto.CashCountResponseDto>().entryId)

            val zBonResponse = client.post("/api/z-bon") { bearerAuth(token) }
            assertEquals(HttpStatusCode.Created, zBonResponse.status, zBonResponse.bodyAsText())

            run {
                val difference = db.seed.header(entryId)
                assertNotNull(
                    difference.zBonId,
                    "the drawer difference must be swept into the closing that followed it, " +
                        "not stranded for the next one",
                )
                assertEquals(
                    KassenbuchEntryType.CASH_SURPLUS,
                    difference.entryType,
                    "sanity: the swept entry is the difference this test booked",
                )
            }
        }
}
