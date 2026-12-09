package org.example.project.features.document

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.builtins.ListSerializer
import org.example.project.core.domain.dto.document.DocumentDto
import org.example.project.core.error.ProblemDetail
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.documents.createDocument
import org.example.project.testutils.seed.documents.findDocument
import org.example.project.testutils.seed.documents.signedKassenbuchEntryRow
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.testJson
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * Pins the document-link routes on today's code: creating links to a bank statement, the refusals,
 * the as-document-then-as-statement listing, deleting a link, the delete refusals a link or a
 * Kassenbuch entry cause, and the detail's `linkCount`.
 *
 * Fixtures are written through the production repositories (the Kassenbuch entry as a row); the
 * routes are driven through the test client, because the status code is the behaviour.
 */
@Tag("testdb")
@DisplayName("Document links (characterisation)")
class DocumentLinkCharacterisationTest {
    private lateinit var repository: TestSeed
    private lateinit var db: TestDbScope

    private fun adminId(): UUID = repository.employeeByUsername("admin").id

    private var counter = 0

    private fun document(
        name: String,
        fileType: String,
    ): Long =
        run {
            repository
                .createDocument(
                    filename = name,
                    fileType = fileType,
                    filePath = "/nonexistent/$name",
                    fileSize = 10L,
                    uploadedAt = LocalDateTime(2026, 3, 1, 10, ++counter),
                    uploadedBy = adminId(),
                    contentHash = "hash-$name",
                ).id
        }

    /** A Kassenbuch entry linked to [documentId]: a SIGNED historic entry shape, written as a row. */
    private fun kassenbuchEntryLinkedTo(documentId: Long): Long =
        repository.signedKassenbuchEntryRow(
            shopId = repository.read { repository.repository<ShopInfoRepository>().first()!!.shopId },
            employeeId = adminId(),
            linkedDocumentId = documentId,
            belegNr = "2026-03-0001",
            belegDatum = "01.03.2026",
            belegtext = "Büromaterial",
            totalAmount = "-12.0000",
            currentBalance = "88.0000",
        )

    private fun scenario(check: suspend (HttpClient, String) -> Unit) =
        testDbApp(setupData = { scope ->
            db = scope
            repository = scope.seed
            scope.seed.shop()
            scope.seed.admin()
        }) { client, _ -> check(client, TestAuthHelper.loginAsAdmin(client)) }

    private suspend fun link(
        client: HttpClient,
        token: String,
        documentIds: List<Long>,
        statementId: Long,
        notes: String? = null,
    ): HttpResponse =
        client.post("/api/documents/link") {
            bearerAuth(token)
            val body =
                testJson.encodeToString(
                    DocumentDto.CreateDocumentLinkRequestDto.serializer(),
                    DocumentDto.CreateDocumentLinkRequestDto(documentIds, statementId, notes),
                )
            setBody(TextContent(body, ContentType.Application.Json))
        }

    private fun links(response: HttpResponse): List<DocumentDto.DocumentLinkResponseDto> =
        kotlinx.coroutines.runBlocking {
            testJson.decodeFromString(ListSerializer(DocumentDto.DocumentLinkResponseDto.serializer()), response.bodyAsText())
        }

    private suspend fun linkedOf(
        client: HttpClient,
        token: String,
        id: Long,
    ): List<DocumentDto.DocumentLinkResponseDto> {
        val response = client.get("/api/documents/$id/linked") { bearerAuth(token) }
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return links(response)
    }

    private suspend fun problem(response: HttpResponse): ProblemDetail = testJson.decodeFromString(ProblemDetail.serializer(), response.bodyAsText())

    @Test
    fun `linking two documents to a statement answers both links`() =
        scenario { client, token ->
            val first = document("rechnung-1.pdf", "INVOICE")
            val second = document("vertrag-1.pdf", "CONTRACTS")
            val statement = document("auszug.pdf", "BANK_STATEMENT")

            val response = link(client, token, listOf(first, second), statement, notes = "Zahlung März")
            assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
            val answered = links(response)

            val storedIds = db.sql.longs("SELECT id FROM document_links").toSet()
            assertEquals(storedIds, answered.map { it.id }.toSet(), "each answered id is a stored link")
            assertEquals(
                listOf(
                    listOf(first, "rechnung-1.pdf", "INVOICE", statement, "auszug.pdf", adminId().toString(), "Zahlung März"),
                    listOf(second, "vertrag-1.pdf", "CONTRACTS", statement, "auszug.pdf", adminId().toString(), "Zahlung März"),
                ),
                answered.map {
                    listOf(it.documentId, it.documentFilename, it.documentType, it.bankStatementDocumentId, it.bankStatementFilename, it.linkedBy, it.notes)
                },
            )
        }

    @Test
    fun `a link to a non-statement document is a 400`() =
        scenario { client, token ->
            val first = document("rechnung-1.pdf", "INVOICE")
            val notAStatement = document("rechnung-2.pdf", "INVOICE")

            val response = link(client, token, listOf(first), notAStatement)
            assertEquals(HttpStatusCode.BadRequest, response.status, response.bodyAsText())
            assertEquals("Document must be of type BANK_STATEMENT", problem(response).detail)
            assertEquals(0L, db.sql.long("SELECT count(*) FROM document_links"))
        }

    @Test
    fun `a duplicate link`() =
        scenario { client, token ->
            val first = document("rechnung-1.pdf", "INVOICE")
            val statement = document("auszug.pdf", "BANK_STATEMENT")
            assertEquals(HttpStatusCode.Created, link(client, token, listOf(first), statement).status)

            val duplicate = link(client, token, listOf(first), statement)
            // PINNED DEFECT (today: 500; intended 409 per route KDoc) — flip when fixed.
            // Cause: IllegalStateException "Link already exists between these documents" reaches StatusPages' Throwable handler.
            assertEquals(HttpStatusCode.InternalServerError, duplicate.status, duplicate.bodyAsText())
            assertEquals(1L, db.sql.long("SELECT count(*) FROM document_links"))
        }

    @Test
    fun `a link to an unknown document`() =
        scenario { client, token ->
            val statement = document("auszug.pdf", "BANK_STATEMENT")

            val unknownDocument = link(client, token, listOf(987_654L), statement)
            // PINNED DEFECT (today: 500; intended 404 per route KDoc) — flip when fixed.
            // Cause: NoSuchElementException "Document not found: 987654" reaches StatusPages' Throwable handler.
            assertEquals(HttpStatusCode.InternalServerError, unknownDocument.status, unknownDocument.bodyAsText())

            val first = document("rechnung-1.pdf", "INVOICE")
            val unknownStatement = link(client, token, listOf(first), 987_654L)
            // PINNED DEFECT (today: 500; intended 404 per route KDoc) — flip when fixed. Same exception, statement end.
            assertEquals(HttpStatusCode.InternalServerError, unknownStatement.status, unknownStatement.bodyAsText())
            assertEquals(0L, db.sql.long("SELECT count(*) FROM document_links"))
        }

    @Test
    fun `links are listed as-document then as-statement`() =
        scenario { client, token ->
            val invoice = document("rechnung-1.pdf", "INVOICE")
            val statement = document("auszug-1.pdf", "BANK_STATEMENT")
            val otherStatement = document("auszug-2.pdf", "BANK_STATEMENT")
            // statement is the document side of one link and the statement side of another.
            assertEquals(HttpStatusCode.Created, link(client, token, listOf(statement), otherStatement).status)
            assertEquals(HttpStatusCode.Created, link(client, token, listOf(invoice), statement).status)

            val ofStatement = linkedOf(client, token, statement)
            assertEquals(
                listOf(statement to otherStatement, invoice to statement),
                ofStatement.map { it.documentId to it.bankStatementDocumentId },
                "the links where it is the document first, then those where it is the statement",
            )
            val fromInvoice = linkedOf(client, token, invoice)
            val fromOther = linkedOf(client, token, otherStatement)
            assertEquals(ofStatement.toSet(), (fromInvoice + fromOther).toSet(), "the same links from either end")
            assertEquals(emptyList(), linkedOf(client, token, 987_654L), "an unknown id lists nothing")
        }

    @Test
    fun `deleting an unknown link is a 404`() =
        scenario { client, token ->
            val response = client.delete("/api/documents/link/987654") { bearerAuth(token) }
            assertEquals(HttpStatusCode.NotFound, response.status, response.bodyAsText())
            val body = problem(response)
            assertEquals("RESOURCE_NOT_FOUND", body.code)
            assertEquals("Document link with id=987654 not found", body.detail)

            val invoice = document("rechnung-1.pdf", "INVOICE")
            val statement = document("auszug.pdf", "BANK_STATEMENT")
            val created = links(link(client, token, listOf(invoice), statement)).single()
            val deleted = client.delete("/api/documents/link/${created.id}") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, deleted.status, deleted.bodyAsText())
            assertEquals(0L, db.sql.long("SELECT count(*) FROM document_links"))
            assertEquals(HttpStatusCode.NotFound, client.delete("/api/documents/link/${created.id}") { bearerAuth(token) }.status)
        }

    @Test
    fun `a linked document cannot be deleted (409 DELETE_HAS_REFERENCES)`() =
        scenario { client, token ->
            val invoice = document("rechnung-1.pdf", "INVOICE")
            val statement = document("auszug.pdf", "BANK_STATEMENT")
            assertEquals(HttpStatusCode.Created, link(client, token, listOf(invoice), statement).status)

            listOf(invoice, statement).forEach { id ->
                val response = client.delete("/api/documents/$id") { bearerAuth(token) }
                assertEquals(HttpStatusCode.Conflict, response.status, response.bodyAsText())
                val body = problem(response)
                assertEquals("DELETE_HAS_REFERENCES", body.code)
                assertEquals("Document is referenced by DocumentLink and cannot be deleted", body.detail)
            }
            listOf(invoice, statement).forEach { assertEquals(true, repository.findDocument(it)!!.isActive) }
        }

    @Test
    fun `a Kassenbuch-linked document cannot be deleted (409)`() =
        scenario { client, token ->
            val beleg = document("beleg.pdf", "INVOICE")
            kassenbuchEntryLinkedTo(beleg)

            val response = client.delete("/api/documents/$beleg") { bearerAuth(token) }
            assertEquals(HttpStatusCode.Conflict, response.status, response.bodyAsText())
            val body = problem(response)
            assertEquals("DELETE_HAS_REFERENCES", body.code)
            assertEquals("Document is referenced by KassenbuchHeader and cannot be deleted", body.detail)
            assertEquals(true, repository.findDocument(beleg)!!.isActive)
        }

    @Test
    fun `the detail's linkCount counts both directions and the Kassenbuch link`() =
        scenario { client, token ->
            val invoice = document("rechnung-1.pdf", "INVOICE")
            val statement = document("auszug-1.pdf", "BANK_STATEMENT")
            val otherStatement = document("auszug-2.pdf", "BANK_STATEMENT")
            assertEquals(HttpStatusCode.Created, link(client, token, listOf(statement), otherStatement).status)
            assertEquals(HttpStatusCode.Created, link(client, token, listOf(invoice), statement).status)
            val header = kassenbuchEntryLinkedTo(statement)

            val response = client.get("/api/documents/$statement") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            val detail = testJson.decodeFromString(DocumentDto.DocumentResponseDto.serializer(), response.bodyAsText())
            assertEquals(3, detail.linkCount, "one link each way plus the Kassenbuch entry")
            assertEquals(listOf(DocumentDto.LinkedBankStatementSummary(otherStatement, "auszug-2.pdf")), detail.linkedBankStatements)
            assertEquals(listOf(DocumentDto.LinkedDocumentSummary(invoice, "rechnung-1.pdf")), detail.linkedDocuments)
            val kassenbuch = assertNotNull(detail.linkedKassenbuch)
            assertEquals(header, kassenbuch.headerId)
            assertEquals("2026-03-0001", kassenbuch.belegNr)

            val invoiceDetail =
                testJson.decodeFromString(
                    DocumentDto.DocumentResponseDto.serializer(),
                    client.get("/api/documents/$invoice") { bearerAuth(token) }.bodyAsText(),
                )
            assertEquals(1, invoiceDetail.linkCount)
            assertEquals(listOf(DocumentDto.LinkedBankStatementSummary(statement, "auszug-1.pdf")), invoiceDetail.linkedBankStatements)
        }
}
