package org.example.project.routes

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.documents.documentRow
import org.example.project.testutils.seed.documents.invoice
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** HTTP contract of `GET /api/documents/{id}/metadata`: the cheap metadata read without the file details. */
@Tag("testdb")
class DocumentMetadataRoutesTest {
    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    @Test
    fun `returns the document's status and its normalized invoice metadata with exact money strings`() {
        var documentId = 0L
        testDbApp(setupData = { db ->
            val admin = db.seed.admin()
            documentId = db.seed.documentRow("rechnung-17.pdf", admin.id)
            db.seed.invoice(
                sourceDocumentId = documentId,
                invoiceNumber = "RE-2027-17",
                issueDate = LocalDateTime(2027, 3, 4, 0, 0),
                sellerName = "Getraenke Mueller GmbH",
                taxExclusiveTotal = BigDecimal("100.0000"),
                taxTotal = BigDecimal("19.0000"),
                taxInclusiveTotal = BigDecimal("119.0000"),
                amountDue = BigDecimal("119.0000"),
            )
        }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)

            val res = client.get("/api/documents/$documentId/metadata") { bearerAuth(token) }

            assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
            val body = obj(res.bodyAsText())
            assertEquals(documentId, body.getValue("id").jsonPrimitive.long)
            assertEquals("rechnung-17.pdf", body.getValue("filename").jsonPrimitive.content)
            assertEquals("INVOICE", body.getValue("fileType").jsonPrimitive.content)
            val invoice = body.getValue("invoiceMetadata").jsonObject
            assertEquals("RE-2027-17", invoice.getValue("invoiceNumber").jsonPrimitive.content)
            assertEquals("Getraenke Mueller GmbH", invoice.getValue("vendorName").jsonPrimitive.content)
            assertEquals("100.00", invoice.getValue("netAmount").jsonPrimitive.content)
            assertEquals("19.00", invoice.getValue("taxAmount").jsonPrimitive.content)
            assertEquals("119.00", invoice.getValue("grossAmount").jsonPrimitive.content)
            assertTrue(!res.bodyAsText().contains("filePath"), "the metadata read carries no file details")
        }
    }

    @Test
    fun `answers 404 for an unknown document, 400 for a malformed id and 401 without a token`() =
        testDbApp(setupData = { it.seed.admin() }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            assertEquals(HttpStatusCode.NotFound, client.get("/api/documents/987654/metadata") { bearerAuth(token) }.status)
            assertEquals(HttpStatusCode.BadRequest, client.get("/api/documents/abc/metadata") { bearerAuth(token) }.status)
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/documents/1/metadata").status)
        }
}
