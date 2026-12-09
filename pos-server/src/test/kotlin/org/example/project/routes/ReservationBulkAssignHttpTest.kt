package org.example.project.routes

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.routesrest.reservation
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** HTTP contract of `POST /api/reservations/bulk-auto-assign`. */
@Tag("testdb")
class ReservationBulkAssignHttpTest {
    private var fits = 0L
    private var noRoom = 0L

    private suspend fun HttpClient.bulk(
        token: String,
        json: String,
    ): HttpResponse =
        post("/api/reservations/bulk-auto-assign") {
            bearerAuth(token)
            setBody(TextContent(json, ContentType.Application.Json))
        }

    private fun app(block: suspend io.ktor.server.testing.ApplicationTestBuilder.(HttpClient) -> Unit) =
        testDbApp(setupData = { db ->
            db.seed.shop()
            val admin = db.seed.admin()
            db.seed.cashier()
            db.seed.table("T1", 6)
            val date = LocalDate(2026, 3, 20)
            val time = LocalTime(18, 0)
            fits = db.seed.reservation(employee = admin, partySize = 4, reservationDate = date, reservationTime = time, durationMinutes = 120).id
            noRoom =
                db.seed
                    .reservation(
                        employee = admin,
                        guestName = "Second",
                        partySize = 4,
                        reservationDate = date,
                        reservationTime = time,
                        durationMinutes = 120,
                    ).id
        }) { client, _ -> block(client) }

    @Test
    fun `each reservation is reported with its own outcome`() =
        app { client ->
            val token = TestAuthHelper.loginAsAdmin(client)

            val response = client.bulk(token, """{"reservationIds":[$fits,$noRoom]}""")
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals(1, body.getValue("successCount").jsonPrimitive.int)
            assertEquals(1, body.getValue("failCount").jsonPrimitive.int)
            val results = body.getValue("results").jsonArray.map { it.jsonObject }
            assertEquals(true, results[0].getValue("success").jsonPrimitive.boolean)
            assertEquals(listOf("T1"), results[0].getValue("assignedTables").jsonArray.map { it.jsonPrimitive.content })
            assertEquals(false, results[1].getValue("success").jsonPrimitive.boolean)
            assertEquals(
                noRoom,
                results[1]
                    .getValue("reservationId")
                    .jsonPrimitive.content
                    .toLong(),
            )
        }

    @Test
    fun `an unknown reservation is 404, as the route documents`() =
        app { client ->
            val token = TestAuthHelper.loginAsAdmin(client)

            val response = client.bulk(token, """{"reservationIds":[$fits,999999]}""")
            assertEquals(HttpStatusCode.NotFound, response.status, response.bodyAsText())
        }

    @Test
    fun `a malformed body and an empty id list are 400`() =
        app { client ->
            val token = TestAuthHelper.loginAsAdmin(client)

            assertEquals(HttpStatusCode.BadRequest, client.bulk(token, "{not json").status)
            assertEquals(HttpStatusCode.BadRequest, client.bulk(token, """{"reservationIds":"x"}""").status)
            val empty = client.bulk(token, """{"reservationIds":[]}""")
            assertEquals(HttpStatusCode.BadRequest, empty.status, empty.bodyAsText())
        }

    @Test
    fun `it needs a token, and a cashier holds the reservation-write capability`() =
        app { client ->
            val cashier = TestAuthHelper.loginAsCashier(client)

            assertEquals(HttpStatusCode.Unauthorized, client.post("/api/reservations/bulk-auto-assign").status)
            assertEquals(HttpStatusCode.OK, client.bulk(cashier, """{"reservationIds":[$fits]}""").status)
        }
}
