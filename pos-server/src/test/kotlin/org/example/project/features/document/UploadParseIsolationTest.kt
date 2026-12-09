package org.example.project.features.document

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.document.DocumentDto
import org.example.project.einvoice.EInvoiceParseResult
import org.example.project.einvoice.EInvoiceParser
import org.example.project.einvoice.model.EInvoice
import org.example.project.einvoice.model.EInvoiceFormat
import org.example.project.einvoice.model.EInvoiceParty
import org.example.project.einvoice.model.EInvoiceVatBreakdown
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.dsl.module
import java.io.File
import java.math.BigDecimal
import kotlin.test.assertEquals

/**
 * The e-invoice parse runs in a transaction of its own, after the upload's has committed: an invoice
 * that cannot be stored must leave the uploaded document behind, marked `FAILED`, with no invoice.
 *
 * The parser is replaced through Koin by one that "reads" an invoice whose number (300 characters)
 * overflows `invoice.invoice_number` (varchar 100), which H2 enforces, so the invoice insert fails.
 */
@Tag("testdb")
@DisplayName("Upload — a failed invoice store leaves the document committed")
class UploadParseIsolationTest {
    private fun fixture(name: String): ByteArray =
        checkNotNull(javaClass.getResourceAsStream("/corpus/$name")) {
            "missing test fixture /corpus/$name"
        }.use { it.readBytes() }

    private val oversized =
        EInvoice(
            format = EInvoiceFormat.FACTUR_X,
            invoiceNumber = "X".repeat(300),
            issueDate = LocalDate(2026, 3, 4),
            currency = "EUR",
            seller = EInvoiceParty(name = "Kaffeerösterei Nord GmbH"),
            vatBreakdown =
                listOf(
                    EInvoiceVatBreakdown(
                        categoryCode = "S",
                        rate = BigDecimal("19.00"),
                        taxableAmount = BigDecimal("100.0000"),
                        vatAmount = BigDecimal("19.0000"),
                    ),
                ),
            taxInclusiveTotal = BigDecimal("119.0000"),
        )

    private val parserOverride =
        module {
            single<EInvoiceParser> { EInvoiceParser { _, _ -> EInvoiceParseResult.Success(oversized) } }
        }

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

    @Test
    fun `an invoice that cannot be stored leaves the uploaded document committed and FAILED`() {
        val root = File(System.getProperty("java.io.tmpdir"), "upload-parse-isolation-${System.nanoTime()}").also { it.mkdirs() }
        try {
            testDbApp(
                setupData = { db ->
                    db.seed.shop()
                    db.seed.admin()
                    db.seed.manager()
                },
                overrides = listOf(parserOverride),
            ) { client, db ->
                useTemporaryStorage(client, root)
                val token = TestAuthHelper.loginAsManager(client)
                val response =
                    client.post("/api/documents/upload") {
                        bearerAuth(token)
                        setBody(
                            MultiPartFormDataContent(
                                formData {
                                    append("fileType", "INVOICE")
                                    append(
                                        key = "file",
                                        value = fixture("plain-scan.pdf"),
                                        headers =
                                            Headers.build {
                                                append(HttpHeaders.ContentType, ContentType.Application.OctetStream.toString())
                                                append(HttpHeaders.ContentDisposition, "filename=\"plain-scan.pdf\"")
                                            },
                                    )
                                },
                            ),
                        )
                    }
                assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
                val id = response.body<DocumentDto.DocumentResponseDto>().id

                val row = db.sql.rows("SELECT processing_status, is_active FROM documents WHERE id = ?", id).single()
                assertEquals("FAILED", row["processing_status"])
                assertEquals(true, row["is_active"])
                assertEquals(0L, db.sql.long("SELECT count(*) FROM invoice"), "no invoice row, not even a partial one")
            }
        } finally {
            root.deleteRecursively()
        }
    }
}
