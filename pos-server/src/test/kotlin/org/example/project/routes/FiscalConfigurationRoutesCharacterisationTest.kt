package org.example.project.routes

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.example.project.core.domain.dto.setup.ShopConfigurationDto
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.testJson
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The fiscal setup routes (`FiscalConfigurationRoutes`) on the start code of the fiscal slice-6
 * move, which puts their queries behind a service and must keep every answer and every stored
 * value: the cash-book transfer target `PUT` (each refusal, off, a book, and the raw
 * `shop_configuration` value), the Beleg-age `PUT`'s refusal body and stored value (its read-back is
 * [KassenbuchBelegAgeConfigRoutesTest]'s), and the Kassenmeldung routes' `{"error": …}` bodies,
 * verbatim (they answer outside the problem+json envelope today, ruling R6-Q7 (a) keeps that).
 *
 * `ShopConfigurationManager` caches process-wide, so every test that changes a setting puts it back.
 */
@DisplayName("Config — fiscal setup routes (start-code characterisation)")
@Tag("testdb")
class FiscalConfigurationRoutesCharacterisationTest {
    private val transferPath = "/api/v1/config/1/cash-book-transfer-target"
    private val belegAgePath = "/api/v1/config/1/kassenbuch-beleg-age"

    @Test
    fun `the transfer target refuses an unknown, the fiscal and an inactive book and stores off or a book id`() =
        testDbApp(setupData = { db -> seedShop(db) }) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val (fiscalId, safeId, inactiveId) = books(db)
            // The first configuration read of a shop without settings seeds every default
            // (`ShopConfigurationManager.readShopSettings`); read once, so a refusal is compared with them.
            assertNull(transferTarget(client, token))
            val seeded = storedValue(db, ConfigKey.CASH_BOOK_TRANSFER_TARGET.key)
            try {
                val unknown = client.putJson(token, transferPath, """{"cashBookId":987654}""")
                assertProblem(unknown, HttpStatusCode.NotFound, "RESOURCE_NOT_FOUND", "Cash book with id=987654 not found")

                val fiscal = client.putJson(token, transferPath, """{"cashBookId":$fiscalId}""")
                assertProblem(
                    fiscal,
                    HttpStatusCode.UnprocessableEntity,
                    "VALIDATION_FAILED",
                    "'Ladenkasse' is the fiscal Ladenkasse and cannot be its own transfer target",
                )

                // The lookup lists active books only (`CashBookService.list()`'s default), so an inactive
                // book is not found at all: 404, not 422 (ruling R6-Q11 keeps that).
                val inactive = client.putJson(token, transferPath, """{"cashBookId":$inactiveId}""")
                assertProblem(inactive, HttpStatusCode.NotFound, "RESOURCE_NOT_FOUND", "Cash book with id=$inactiveId not found")
                assertEquals("\"\"", seeded, "the seeded default: off")
                assertEquals(seeded, storedValue(db, ConfigKey.CASH_BOOK_TRANSFER_TARGET.key), "a refused PUT stores nothing")

                val toSafe = client.putJson(token, transferPath, """{"cashBookId":$safeId}""")
                assertEquals(HttpStatusCode.OK, toSafe.status, toSafe.bodyAsText())
                assertEquals("""{"shopId":1,"cashBookId":$safeId}""", toSafe.bodyAsText())
                assertEquals("\"$safeId\"", storedValue(db, ConfigKey.CASH_BOOK_TRANSFER_TARGET.key))
                assertEquals(safeId, transferTarget(client, token))

                val off = client.putJson(token, transferPath, """{"cashBookId":null}""")
                assertEquals(HttpStatusCode.OK, off.status, off.bodyAsText())
                assertEquals("""{"shopId":1,"cashBookId":null}""", off.bodyAsText())
                assertEquals("\"\"", storedValue(db, ConfigKey.CASH_BOOK_TRANSFER_TARGET.key))
                assertNull(transferTarget(client, token))
            } finally {
                client.putJson(token, transferPath, """{"cashBookId":null}""")
            }
        }

    @Test
    fun `the Beleg-age limit refuses with a problem body and stores the plain number`() =
        testDbApp(setupData = { db -> seedShop(db) }) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            client.get(belegAgePath) { bearerAuth(token) }
            val seeded = storedValue(db, ConfigKey.KASSENBUCH_MAX_BELEG_AGE_DAYS.key)
            try {
                for (days in listOf(367, 0)) {
                    val refused = client.putJson(token, belegAgePath, """{"maxAgeDays":$days}""")
                    assertProblem(refused, HttpStatusCode.UnprocessableEntity, "VALIDATION_FAILED", "maxAgeDays must be between 1 and 366, got $days")
                    assertEquals(seeded, storedValue(db, ConfigKey.KASSENBUCH_MAX_BELEG_AGE_DAYS.key), "a refused PUT stores nothing (seeded: $seeded)")
                }

                for (days in listOf(1, 366)) {
                    val saved = client.putJson(token, belegAgePath, """{"maxAgeDays":$days}""")
                    assertEquals(HttpStatusCode.OK, saved.status, saved.bodyAsText())
                    assertEquals("""{"shopId":1,"maxAgeDays":$days}""", saved.bodyAsText())
                    assertEquals("\"$days\"", storedValue(db, ConfigKey.KASSENBUCH_MAX_BELEG_AGE_DAYS.key), "stored value for $days")
                }
            } finally {
                client.putJson(token, belegAgePath, """{"maxAgeDays":31}""")
            }
        }

    @Test
    fun `the Kassenmeldung of an unknown shop answers 404 problem+json, the PDF too, and a bad id 400`() =
        testDbApp(setupData = { db -> seedShop(db) }) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)

            // Follow-up 33: the routes answer in the standard error format, like every other route.
            val data = client.get("/api/v1/config/987654/kassen-meldung") { bearerAuth(token) }
            assertProblem(data, HttpStatusCode.NotFound, "RESOURCE_NOT_FOUND", "Shop not found for id: 987654")

            val pdf = client.get("/api/v1/config/987654/kassen-meldung/pdf") { bearerAuth(token) }
            assertProblem(pdf, HttpStatusCode.NotFound, "RESOURCE_NOT_FOUND", "Shop not found for id: 987654")

            for (path in listOf("/api/v1/config/x/kassen-meldung", "/api/v1/config/x/kassen-meldung/pdf")) {
                assertProblem(client.get(path) { bearerAuth(token) }, HttpStatusCode.BadRequest, "INVALID_REQUEST", "Invalid shop ID")
            }
        }

    @Test
    fun `the Kassenmeldung with the TSE unreachable answers 200 with the TSE fields null`() =
        testDbApp(setupData = { db -> seedShop(db) }) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)

            val response = client.get("/api/v1/config/1/kassen-meldung") { bearerAuth(token) }

            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            // The raw body text, so the bytes are pinned, not only the decoded record (ruling R6-Q7 (a)).
            assertEquals(
                (
                    """{"betriebsstaetteName":"Test Shop","betriebsstaetteStreet":"123 Test Street"""" +
                        ""","betriebsstaetteZip":"12345","betriebsstaetteCity":"Test City"""" +
                        ""","betriebsstaetteCountry":"DE","kasseSeriennr":"","kasseBrand":""""" +
                        ""","kasseModell":"Desktop/Server POS","kasseSwBrand":"","kasseSwVersion":""""" +
                        ""","artDesAufzeichnungssystems":"Computergestützte/PC-Kassensysteme","anschaffung":null""" +
                        ""","inbetriebnahme":"","tseSerialNumberHex":null,"tseDescription":null""" +
                        ""","tseCertificateExpirationDate":null,"tseFormFactor":null,"tseBsiCertId":null}"""
                ),
                response.bodyAsText(),
            )
        }

    // ── fixtures ─────────────────────────────────────────────────────────────────────────────────

    private fun seedShop(db: TestDbScope) {
        db.seed.admin()
        db.seed.shop()
    }

    /** The fiscal book, an active safe and a deactivated book of shop 1, as their ids. */
    private fun books(db: TestDbScope): Triple<Long, Long, Long> {
        val fiscal = db.seed.fiscalBook(1L)
        val safe = db.seed.cashBook(1L, "Tresor", isFiscal = false, datevAccount = "1360")
        val inactive = db.seed.cashBook(1L, "Alte Kasse", isFiscal = false, datevAccount = "1361")
        db.seed.rows.update("cash_book", mapOf("is_active" to false), mapOf("id" to inactive.id))
        return Triple(fiscal.id, safe.id, inactive.id)
    }

    /** The raw `shop_configuration.value` of [key] for shop 1, as JSON text; null when no row exists. */
    private fun storedValue(
        db: TestDbScope,
        key: String,
    ): String? = db.sql.strings("SELECT \"value\"::text FROM shop_configuration WHERE shop_id = 1 AND \"key\" = ?", key).singleOrNull()

    private suspend fun transferTarget(
        client: HttpClient,
        token: String,
    ): Long? {
        val body = client.get(transferPath) { bearerAuth(token) }.bodyAsText()
        return testJson.decodeFromString<ShopConfigurationDto.CashBookTransferTargetResponseDto>(body).cashBookId
    }

    private suspend fun HttpClient.putJson(
        token: String,
        path: String,
        body: String,
    ): HttpResponse =
        put(path) {
            bearerAuth(token)
            setBody(TextContent(body, ContentType.Application.Json))
        }

    private suspend fun assertProblem(
        response: HttpResponse,
        status: HttpStatusCode,
        code: String,
        detail: String,
    ) {
        val text = response.bodyAsText()
        assertEquals(status, response.status, text)
        val problem = testJson.parseToJsonElement(text).jsonObject
        assertEquals(code, problem["code"]?.jsonPrimitive?.content, text)
        assertEquals(detail, problem["detail"]?.jsonPrimitive?.content, text)
    }
}
