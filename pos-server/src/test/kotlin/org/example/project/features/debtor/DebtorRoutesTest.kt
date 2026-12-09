package org.example.project.features.debtor

import io.ktor.client.call.*
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import org.example.project.core.domain.dto.debtor.DebtorDto
import org.example.project.core.error.PosErrorCode
import org.example.project.core.error.ProblemDetail
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.documents.salesInvoiceRow
import org.example.project.testutils.seed.firstShop
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.testJson
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

@Tag("testdb")
@DisplayName("Debtor Routes")
class DebtorRoutesTest {
    private fun createRequest(
        name: String = "Musterfirma GmbH",
        debtorNo: String? = null,
    ) = DebtorDto.CreateRequestDto(
        name = name,
        street = "Industriestr. 5",
        zip = "10117",
        city = "Berlin",
        debtorNo = debtorNo,
    )

    @Test
    fun `POST creates a debtor and GET lists it`() =
        testDbApp(setupData = { db ->
            db.seed.shop()
            db.seed.admin()
        }) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)

            val created =
                client
                    .post("/api/debtors") {
                        bearerAuth(token)
                        contentType(ContentType.Application.Json)
                        setBody(createRequest())
                    }.also { assertEquals(HttpStatusCode.Created, it.status) }
                    .body<DebtorDto.ResponseDto>()

            assertEquals("Musterfirma GmbH", created.name)
            assertEquals(0L, created.salesInvoiceCount)

            val list =
                client
                    .get("/api/debtors") { bearerAuth(token) }
                    .also { assertEquals(HttpStatusCode.OK, it.status) }
                    .body<DebtorDto.ListResponseDto>()

            assertEquals(1L, list.total)
            assertEquals(created.id, list.items.single().id)
        }

    @Test
    fun `GET by id returns the debtor and PUT replaces its fields`() =
        testDbApp(setupData = { db ->
            db.seed.shop()
            db.seed.admin()
        }) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val created =
                client
                    .post("/api/debtors") {
                        bearerAuth(token)
                        contentType(ContentType.Application.Json)
                        setBody(createRequest())
                    }.body<DebtorDto.ResponseDto>()

            val fetched =
                client
                    .get("/api/debtors/${created.id}") { bearerAuth(token) }
                    .also { assertEquals(HttpStatusCode.OK, it.status) }
                    .body<DebtorDto.ResponseDto>()
            assertEquals(created.id, fetched.id)

            val updated =
                client
                    .put("/api/debtors/${created.id}") {
                        bearerAuth(token)
                        contentType(ContentType.Application.Json)
                        setBody(DebtorDto.UpdateRequestDto(name = "Musterfirma Handels GmbH", city = "Hamburg"))
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }
                    .body<DebtorDto.ResponseDto>()

            assertEquals("Musterfirma Handels GmbH", updated.name)
            assertEquals("Hamburg", updated.city)
            assertEquals(null, updated.street, "a full replace nulls an omitted optional")
        }

    @Test
    fun `POST with a taken debtor number returns 409`() =
        testDbApp(setupData = { db ->
            db.seed.shop()
            db.seed.admin()
        }) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            client.post("/api/debtors") {
                bearerAuth(token)
                contentType(ContentType.Application.Json)
                setBody(createRequest(name = "Erste GmbH", debtorNo = "10247"))
            }

            val response =
                client.post("/api/debtors") {
                    bearerAuth(token)
                    contentType(ContentType.Application.Json)
                    setBody(createRequest(name = "Zweite GmbH", debtorNo = "10247"))
                }

            assertEquals(HttpStatusCode.Conflict, response.status, "the service guard reaches HTTP intact")
        }

    @Test
    fun `DELETE removes an unused debtor but refuses an invoiced one`() =
        testDbApp(setupData = { db ->
            db.seed.shop()
            db.seed.admin()
        }) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val unused =
                client
                    .post("/api/debtors") {
                        bearerAuth(token)
                        contentType(ContentType.Application.Json)
                        setBody(createRequest(name = "Tippfehler GmbH"))
                    }.body<DebtorDto.ResponseDto>()

            assertEquals(
                HttpStatusCode.NoContent,
                client.delete("/api/debtors/${unused.id}") { bearerAuth(token) }.status,
            )
            assertEquals(
                HttpStatusCode.NotFound,
                client.get("/api/debtors/${unused.id}") { bearerAuth(token) }.status,
            )

            val invoiced =
                client
                    .post("/api/debtors") {
                        bearerAuth(token)
                        contentType(ContentType.Application.Json)
                        setBody(createRequest(name = "Rechnungsempfänger GmbH"))
                    }.body<DebtorDto.ResponseDto>()
            attachAnInvoiceTo(db, invoiced.id)

            assertEquals(
                HttpStatusCode.Conflict,
                client.delete("/api/debtors/${invoiced.id}") { bearerAuth(token) }.status,
            )
            assertEquals(1L, db.sql.long("SELECT COUNT(*) FROM debtor WHERE id = ?", invoiced.id), "a refused delete leaves the row")
        }

    /**
     * NEW-20: the server half of the e-mail guard. The adminApp form refuses `kaputt` on Save; a client
     * that skips that check (or an older one) must still be refused here, on create and on update, with
     * a field error the form can map back onto the e-mail field. Blank stays allowed: the field is
     * optional.
     */
    @Test
    fun `a malformed e-mail is refused with 400 and a field error, a blank one is accepted`() =
        testDbApp(setupData = { db ->
            db.seed.shop()
            db.seed.admin()
        }) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)

            val refused =
                client.post("/api/debtors") {
                    bearerAuth(token)
                    contentType(ContentType.Application.Json)
                    setBody(createRequest().copy(email = "kaputt"))
                }
            assertEquals(HttpStatusCode.BadRequest, refused.status)
            val problem = testJson.decodeFromString(ProblemDetail.serializer(), refused.bodyAsText())
            assertEquals(PosErrorCode.VALIDATION_FAILED.name, problem.code)
            assertEquals(listOf("email" to "INVALID_FORMAT"), problem.errors?.map { it.field to it.code })
            assertEquals(0L, db.sql.long("SELECT COUNT(*) FROM debtor"), "nothing was written")

            val created =
                client
                    .post("/api/debtors") {
                        bearerAuth(token)
                        contentType(ContentType.Application.Json)
                        setBody(createRequest().copy(email = "  "))
                    }.also { assertEquals(HttpStatusCode.Created, it.status) }
                    .body<DebtorDto.ResponseDto>()

            val badUpdate =
                client.put("/api/debtors/${created.id}") {
                    bearerAuth(token)
                    contentType(ContentType.Application.Json)
                    setBody(DebtorDto.UpdateRequestDto(name = created.name, email = "info@firma"))
                }
            assertEquals(HttpStatusCode.BadRequest, badUpdate.status)

            val goodUpdate =
                client
                    .put("/api/debtors/${created.id}") {
                        bearerAuth(token)
                        contentType(ContentType.Application.Json)
                        setBody(DebtorDto.UpdateRequestDto(name = created.name, email = "rechnung@firma.de"))
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }
                    .body<DebtorDto.ResponseDto>()
            assertEquals("rechnung@firma.de", goodUpdate.email)
        }

    @Test
    fun `an unauthenticated request is rejected`() =
        testDbApp(setupData = { db -> db.seed.shop() }) { client, db ->
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/debtors").status)
        }

    /** Points a draft sales invoice of the shop at [debtorId] so the delete guard has something to see. */
    private fun attachAnInvoiceTo(
        db: TestDbScope,
        debtorId: Long,
    ) {
        db.seed.salesInvoiceRow(db.seed.firstShop().shopId, invoiceNumber = null, status = "DRAFT", debtorId = debtorId, buyerName = "Rechnungsempfänger GmbH")
        assertEquals(
            1L,
            db.sql.long("SELECT COUNT(*) FROM sales_invoice WHERE debtor_id = ?", debtorId),
            "the guard has something to see only if the link stuck",
        )
    }

    // FO-03: the adminApp hides debtor create/save/delete below DEBTOR_WRITE; the routes must refuse too.
    @Test
    fun `a cashier cannot create, update or delete a debtor`() =
        testDbApp(setupData = { db ->
            db.seed.shop()
            db.seed.admin()
            db.seed.cashier()
        }) { client, db ->
            val token = TestAuthHelper.loginAsCashier(client)

            val create =
                client.post("/api/debtors") {
                    bearerAuth(token)
                    contentType(ContentType.Application.Json)
                    setBody(createRequest())
                }
            assertEquals(HttpStatusCode.Forbidden, create.status)
            assertEquals(
                HttpStatusCode.Forbidden,
                client
                    .put("/api/debtors/1") {
                        bearerAuth(token)
                        contentType(ContentType.Application.Json)
                        setBody("{}")
                    }.status,
            )
            assertEquals(HttpStatusCode.Forbidden, client.delete("/api/debtors/1") { bearerAuth(token) }.status)
        }
}
