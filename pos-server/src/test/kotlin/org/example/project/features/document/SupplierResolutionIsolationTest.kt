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
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.document.DocumentDto
import org.example.project.features.partner.domain.models.BusinessPartnerRecord
import org.example.project.features.supplier.data.repository.SupplierRepositoryImpl
import org.example.project.features.supplier.domain.repository.SupplierRepository
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.documents.createDocument
import org.example.project.testutils.seed.documents.processingStatus
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.dsl.module
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Creditor resolution runs in a transaction of its own, after the invoice committed, on both paths: a resolver
 * that fails must leave a parsed invoice stored (unlinked) with the document `COMPLETED`, and must leave a
 * hand-captured invoice stored and unlinked with the `201` intact.
 *
 * The `SupplierRepository` is replaced through Koin by one whose `findPartner` throws and counts its calls.
 * The count is what keeps this test honest: without it a resolver that never ran would pass as well as one
 * whose failure was swallowed. Runs on TestDb (PostgreSQL), where a failed statement aborts the transaction it
 * runs in — the behaviour this guards (on H2 a thrown exception did not abort the transaction).
 */
@Tag("testdb")
@DisplayName("Upload — a creditor resolution failure does not cost the parsed invoice")
class SupplierResolutionIsolationTest {
    /** Delegates every call except `findPartner`, which counts and fails. */
    private class FailingFindPartner(
        delegate: SupplierRepository,
    ) : SupplierRepository by delegate {
        val findPartnerCalls = AtomicInteger()

        override fun findPartner(
            vatId: String?,
            taxNumber: String?,
            name: String?,
        ): BusinessPartnerRecord? {
            findPartnerCalls.incrementAndGet()
            throw IllegalStateException("creditor lookup failed (test stub)")
        }
    }

    /** The production `SupplierRepository` wiring (`ReposModule`) wrapped in the failing stub; [stub] is the instance Koin built. */
    private var stub: FailingFindPartner? = null

    private val failingSuppliers =
        module {
            single<SupplierRepository> {
                FailingFindPartner(SupplierRepositoryImpl(get(), ::currentTimeStamp, get())).also { stub = it }
            }
        }

    private fun calls(): Int = checkNotNull(stub) { "the stub was never resolved" }.findPartnerCalls.get()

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

    @Test
    fun `a creditor resolution failure keeps the stored invoice and COMPLETED`() {
        val root = File(System.getProperty("java.io.tmpdir"), "supplier-resolution-isolation-${System.nanoTime()}").also { it.mkdirs() }
        try {
            testDbApp(
                setupData = { db ->
                    db.seed.shop()
                    db.seed.admin()
                    db.seed.manager()
                },
                overrides = listOf(failingSuppliers),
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
                                        value = fixture("xrechnung-ubl.xml"),
                                        headers =
                                            Headers.build {
                                                append(HttpHeaders.ContentType, ContentType.Application.OctetStream.toString())
                                                append(HttpHeaders.ContentDisposition, "filename=\"xrechnung-ubl.xml\"")
                                            },
                                    )
                                },
                            ),
                        )
                    }
                assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
                val id = response.body<DocumentDto.DocumentResponseDto>().id

                assertEquals("COMPLETED", db.processingStatus(id))
                val invoice = db.sql.rows("SELECT supplier_id FROM invoice WHERE source_document_id = ?", id).single()
                assertNull(invoice["supplier_id"], "the failed resolution links no creditor")
                assertTrue(calls() > 0, "the parse path must have reached the injected SupplierRepository")
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `a creditor resolution failure keeps a hand-captured invoice stored and unlinked`() {
        var admin: UUID? = null
        testDbApp(
            setupData = { db ->
                db.seed.shop()
                admin = db.seed.admin().id
            },
            overrides = listOf(failingSuppliers),
        ) { client, db ->
            val documentId =
                db.seed
                    .createDocument(
                        filename = "hand-capture.pdf",
                        fileType = "INVOICE",
                        filePath = "documents/hand-capture.pdf",
                        fileSize = 1_024L,
                        uploadedAt = currentTimeStamp(),
                        uploadedBy = checkNotNull(admin),
                        contentHash = "hash-hand-capture-${System.nanoTime()}",
                        mediaType = "application/pdf",
                    ).id
            val token = TestAuthHelper.loginAsAdmin(client)

            val response =
                client.post("/api/documents/$documentId/invoice") {
                    bearerAuth(token)
                    setBody(
                        TextContent(
                            """
                            {"invoiceNumber":"RE-ISO-1","issueDate":"2026-03-04",
                             "sellerName":"Metro AG","sellerVatId":"DE123456789","taxInclusiveTotal":"119.00"}
                            """.trimIndent(),
                            ContentType.Application.Json,
                        ),
                    )
                }

            assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
            val invoiceId = response.body<DocumentDto.InvoiceDto>().id
            val invoice = db.sql.rows("SELECT source_document_id, supplier_id FROM invoice WHERE id = ?", invoiceId).single()
            assertEquals(documentId, invoice["source_document_id"])
            assertNull(invoice["supplier_id"], "the failed resolution links no creditor")
            assertTrue(calls() > 0, "hand capture must have reached the injected SupplierRepository")
        }
    }
}
