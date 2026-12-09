package org.example.project.features.document

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.document.DocumentDto
import org.example.project.einvoice.EInvoiceParseResult
import org.example.project.einvoice.EInvoiceParser
import org.example.project.features.document.domain.repository.VatBreakdownRow
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.documents.createDocument
import org.example.project.testutils.seed.documents.creditorRow
import org.example.project.testutils.seed.documents.invoice
import org.example.project.testutils.seed.documents.replaceVatBreakdown
import org.example.project.testutils.seed.documents.upsertInvoiceBooking
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.dsl.module
import java.io.File
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Characterisation, taken on the Exposed implementation before the invoice tables move onto
 * `:platform-db`: three invariants of the invoice write paths that no other test pins at the route.
 *
 * - The supplier's assertion (the `invoice` header) and our booking decision (`invoice_booking`)
 *   are written by separate operations, and neither may touch the other.
 * - A ZUGFeRD `MINIMUM`/`BASIC WL` file (`NotConformant`) is stored as a Beleg, marked
 *   `UNPROCESSABLE`, and no invoice is extracted from it.
 * - A hand-captured invoice is linked to the creditor its seller VAT id names.
 *
 * Fixtures go through the production repositories and row writes; assertions read the tables with plain
 * SQL, so nothing here depends on the repository under test.
 */
@Tag("testdb")
@DisplayName("Invoice invariants — characterisation")
class InvoiceInvariantCharacterisationTest {
    private lateinit var repo: TestSeed
    private lateinit var db: TestDbScope

    private fun json(body: String) = TextContent(body, ContentType.Application.Json)

    private fun uploaderId() = repo.employeeByUsername("admin").id

    private fun createDocument(name: String): Long =
        repo
            .createDocument(
                filename = "$name.pdf",
                fileType = "INVOICE",
                filePath = "documents/$name.pdf",
                fileSize = 1_024L,
                uploadedAt = currentTimeStamp(),
                uploadedBy = uploaderId(),
                contentHash = "hash-$name-${System.nanoTime()}",
                mediaType = "application/pdf",
            ).id

    private fun headerSnapshot(invoiceId: Long): Map<String, Any?> = db.sql.rows("SELECT * FROM invoice WHERE id = ?", invoiceId).single()

    private fun bookingSnapshot(invoiceId: Long): Map<String, Any?> = db.sql.rows("SELECT * FROM invoice_booking WHERE invoice_id = ?", invoiceId).single()

    private fun vatSnapshot(invoiceId: Long): List<Map<String, Any?>> =
        db.sql.rows("SELECT * FROM invoice_vat_breakdown WHERE invoice_id = ? ORDER BY id", invoiceId)

    @Test
    fun `a supplier-content write leaves the booking untouched and a booking write leaves the supplier content untouched`() {
        testDbApp(setupData = { scope ->
            db = scope
            repo = scope.seed
            scope.seed.shop()
            scope.seed.admin()
        }) { client, _ ->
            val invoiceId =
                run {
                    val invoice =
                        repo.invoice(
                            sourceDocumentId = createDocument("invariant"),
                            invoiceNumber = "RE-INV-1",
                            issueDate = LocalDateTime(2026, 3, 4, 0, 0),
                            sellerName = "Lieferant Alt GmbH",
                            sellerVatId = "DE111111111",
                            taxExclusiveTotal = BigDecimal("100.00"),
                            taxTotal = BigDecimal("19.00"),
                            taxInclusiveTotal = BigDecimal("119.00"),
                        )
                    repo.replaceVatBreakdown(
                        invoice.id,
                        listOf(VatBreakdownRow("S", BigDecimal("19.00"), BigDecimal("100.00"), BigDecimal("19.00"))),
                    )
                    repo.upsertInvoiceBooking(invoice.id, accountNo = "70000", bookingText = "Ware")
                    invoice.id
                }
            val token = TestAuthHelper.loginAsAdmin(client)

            val bookingBefore = bookingSnapshot(invoiceId)
            val vatBefore = vatSnapshot(invoiceId)
            assertEquals(1, vatBefore.size, "premise: the invoice has a VAT row")
            assertEquals("70000", bookingBefore["account_no"])
            assertEquals("Ware", bookingBefore["booking_text"])

            val content =
                client.put("/api/invoices/$invoiceId") {
                    bearerAuth(token)
                    setBody(
                        json(
                            """
                            {"invoiceNumber":"RE-INV-1","issueDate":"2026-03-04","sellerName":"Lieferant Neu GmbH",
                             "sellerVatId":"DE111111111","taxExclusiveTotal":"100.00","taxTotal":"19.00",
                             "taxInclusiveTotal":"119.00"}
                            """.trimIndent(),
                        ),
                    )
                }
            assertEquals(HttpStatusCode.OK, content.status, content.bodyAsText())
            assertEquals("Lieferant Neu GmbH", headerSnapshot(invoiceId)["seller_name"], "premise: the header write landed")
            assertEquals(bookingBefore, bookingSnapshot(invoiceId), "a supplier-content write must not touch the booking")
            assertEquals(vatBefore, vatSnapshot(invoiceId), "a header write without VAT rows must leave the stored ones")

            val headerBefore = headerSnapshot(invoiceId)
            val booking =
                client.put("/api/invoices/$invoiceId/booking") {
                    bearerAuth(token)
                    setBody(json("""{"buCode":"9"}"""))
                }
            assertEquals(HttpStatusCode.OK, booking.status, booking.bodyAsText())
            val bookingAfter = bookingSnapshot(invoiceId)
            assertEquals("9", bookingAfter["bu_code"], "premise: the booking write landed")
            assertEquals("70000", bookingAfter["account_no"], "a null field leaves the stored value")
            assertEquals("Ware", bookingAfter["booking_text"], "a null field leaves the stored value")
            assertEquals(headerBefore, headerSnapshot(invoiceId), "a booking write must not touch any header column")
        }
    }

    private val notConformantParser =
        module {
            single<EInvoiceParser> {
                EInvoiceParser { _, _ ->
                    EInvoiceParseResult.NotConformant(profile = "MINIMUM", reason = "MINIMUM is a booking aid, not an EN 16931 invoice")
                }
            }
        }

    private fun fixture(name: String): ByteArray =
        checkNotNull(javaClass.getResourceAsStream("/corpus/$name")) {
            "missing test fixture /corpus/$name"
        }.use { it.readBytes() }

    /** Points document storage at a throwaway directory, as `EInvoiceUploadIntegrationTest` does. */
    private suspend fun useTemporaryStorage(
        client: HttpClient,
        root: File,
    ) {
        val token = TestAuthHelper.loginAsAdmin(client)
        val body =
            buildJsonObject {
                put("path", root.absolutePath)
                put("maxUploadSizeMb", 20)
            }.toString()
        val response =
            client.put("/api/v1/config/1/document-storage") {
                bearerAuth(token)
                setBody(TextContent(body, ContentType.Application.Json))
            }
        assertEquals(HttpStatusCode.OK, response.status, "document-storage config must be accepted")
        ShopConfigurationManager.refreshConfiguration()
    }

    private suspend fun upload(
        client: HttpClient,
        token: String,
        fixtureName: String,
    ): HttpResponse =
        client.post("/api/documents/upload") {
            bearerAuth(token)
            setBody(
                MultiPartFormDataContent(
                    formData {
                        append("fileType", "INVOICE")
                        append(
                            key = "file",
                            value = fixture(fixtureName),
                            headers =
                                Headers.build {
                                    append(HttpHeaders.ContentType, ContentType.Application.OctetStream.toString())
                                    append(HttpHeaders.ContentDisposition, "filename=\"$fixtureName\"")
                                },
                        )
                    },
                ),
            )
        }

    @Test
    fun `a not-conformant e-invoice stores the document UNPROCESSABLE and writes no invoice`() {
        val root = File(System.getProperty("java.io.tmpdir"), "invoice-invariant-${System.nanoTime()}").also { it.mkdirs() }
        try {
            testDbApp(
                setupData = { scope ->
                    db = scope
                    repo = scope.seed
                    scope.seed.shop()
                    scope.seed.admin()
                    scope.seed.manager()
                },
                overrides = listOf(notConformantParser),
            ) { client, _ ->
                useTemporaryStorage(client, root)
                val token = TestAuthHelper.loginAsManager(client)
                val response = upload(client, token, "plain-scan.pdf")
                assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
                val documentId = response.body<DocumentDto.DocumentResponseDto>().id

                val row = db.sql.rows("SELECT processing_status, is_active FROM documents WHERE id = ?", documentId).single()
                assertEquals("UNPROCESSABLE", row["processing_status"])
                assertEquals(true, row["is_active"])
                assertEquals(
                    0L,
                    db.sql.long("SELECT count(*) FROM invoice WHERE source_document_id = ?", documentId),
                    "a not-conformant file is a booking aid: nothing may be extracted from it",
                )
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `a hand-captured invoice is linked to the creditor its seller VAT id names`() {
        testDbApp(setupData = { scope ->
            db = scope
            repo = scope.seed
            scope.seed.shop()
            scope.seed.admin()
        }) { client, _ ->
            val (documentId, supplierId) =
                run {
                    // The party and its creditor role as rows: the historic fixture's values (a normalized name, a
                    // creditor number), not what `SupplierRepository.create` would derive.
                    val partnerId =
                        repo.rows.insert(
                            "business_partner",
                            "shop_id" to repo.read { repo.repository<ShopInfoRepository>().first()!!.shopId },
                            "name" to "Metro AG",
                            "normalized_name" to "metro",
                            "vat_id" to "DE123456789",
                            "created_at" to currentTimeStamp(),
                        )
                    val supplierId = repo.creditorRow(partnerId, creditorNo = "70001")
                    createDocument("hand-capture") to supplierId
                }
            val token = TestAuthHelper.loginAsAdmin(client)

            val response =
                client.post("/api/documents/$documentId/invoice") {
                    bearerAuth(token)
                    // A seller name the registry does not know: the VAT id alone must find the creditor.
                    setBody(
                        json(
                            """
                            {"invoiceNumber":"RE-VAT-1","issueDate":"2026-03-04",
                             "sellerName":"Ganz Anders Benannt KG","sellerVatId":"DE123456789",
                             "taxInclusiveTotal":"119.00"}
                            """.trimIndent(),
                        ),
                    )
                }
            assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
            val invoiceId = response.body<DocumentDto.InvoiceDto>().id

            val row = db.sql.rows("SELECT source_document_id, extraction_source, supplier_id FROM invoice WHERE id = ?", invoiceId).single()
            assertEquals(documentId, row["source_document_id"])
            assertEquals("MANUAL", row["extraction_source"])
            assertEquals(supplierId, assertNotNull(row["supplier_id"], "the invoice must be linked"))
            assertTrue(db.sql.long("SELECT count(*) FROM supplier") == 1L, "the existing creditor is reused, not a new one minted")
        }
    }
}
