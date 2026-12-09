package org.example.project.features.document

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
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
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.document.DocumentDto
import org.example.project.core.error.ProblemDetail
import org.example.project.features.document.domain.repository.DocumentRecordRepository
import org.example.project.features.document.domain.service.DocumentManagementService
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.documents.bankStatementMetadata
import org.example.project.testutils.seed.documents.createDocument
import org.example.project.testutils.seed.documents.findDocument
import org.example.project.testutils.seed.documents.softDelete
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.testJson
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.io.File
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pins the document lifecycle on today's code: the content-hash dedupe at the upload route, soft
 * delete and reactivation, the free-form metadata replace, the storage statistics, and both writers
 * of the legacy `document_bank_statement_metadata` row (the upload and the metadata PUT).
 *
 * Fixtures are written through the production repositories (a path rewrite as a row update); the service
 * comes from the running application's Koin; every assertion reads in its own transaction.
 */
@Tag("testdb")
@DisplayName("Document lifecycle (characterisation)")
class DocumentLifecycleCharacterisationTest {
    private lateinit var repository: TestSeed
    private lateinit var db: TestDbScope

    private fun service(): DocumentManagementService = GlobalContext.get().get()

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
        fileType: String = "INVOICE",
        fields: Map<String, String> = emptyMap(),
    ): HttpResponse =
        client.post("/api/documents/upload") {
            bearerAuth(token)
            setBody(
                MultiPartFormDataContent(
                    formData {
                        append("fileType", fileType)
                        fields.forEach { (name, value) -> append(name, value) }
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

    private fun temporaryStorageRoot(): File = File(System.getProperty("java.io.tmpdir"), "document-lifecycle-${System.nanoTime()}").also { it.mkdirs() }

    private fun withApp(check: suspend (HttpClient, File) -> Unit) {
        val root = temporaryStorageRoot()
        try {
            testDbApp(setupData = { scope ->
                db = scope
                repository = scope.seed
                scope.seed.shop()
                scope.seed.admin()
                scope.seed.manager()
            }) { client, _ ->
                useTemporaryStorage(client, root)
                check(client, root)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    private fun adminId(): UUID = repository.employeeByUsername("admin").id

    private fun document(
        name: String,
        fileType: String = "INVOICE",
        fileSize: Long = 10L,
        filePath: String = "/nonexistent/$name",
    ): Long =
        run {
            repository
                .createDocument(
                    filename = name,
                    fileType = fileType,
                    filePath = filePath,
                    fileSize = fileSize,
                    uploadedAt = LocalDateTime(2026, 3, 1, 10, 0),
                    uploadedBy = adminId(),
                    contentHash = "hash-$name",
                ).id
        }

    /** The stored row, read in its own transaction. */
    private fun row(id: Long) = repository.findDocument(id)!!

    /** The legacy bank row of [documentId], read in its own transaction. */
    private fun bankMeta(documentId: Long) =
        repository.read { repository.repository<DocumentRecordRepository>().legacyBankStatementMetadataFor(listOf(documentId)) }.getValue(documentId)

    @Test
    fun `an identical upload is refused with 409 while the first is active, and accepted once it is deleted`() {
        withApp { client, root ->
            val token = TestAuthHelper.loginAsAdmin(client)
            // The stored name carries the upload date, so the same-day leg below only holds when the
            // first and the re-upload fall on one day. Captured here and re-checked after it.
            val dayOfFirstUpload = currentTimeStamp().date

            val first = upload(client, token, "plain-scan.pdf")
            assertEquals(HttpStatusCode.Created, first.status, first.bodyAsText())
            val firstId = first.body<DocumentDto.DocumentResponseDto>().id
            val firstPath = row(firstId).filePath
            assertEquals("application/pdf", row(firstId).mediaType, "media type from the magic bytes, not the octet-stream part")

            val duplicate = upload(client, token, "plain-scan.pdf")
            assertEquals(HttpStatusCode.Conflict, duplicate.status, duplicate.bodyAsText())
            val problem = testJson.decodeFromString(ProblemDetail.serializer(), duplicate.bodyAsText())
            assertEquals("DOCUMENT_DUPLICATE_CONTENT", problem.code)
            assertEquals("Document with identical content already exists", problem.detail)

            val deleted = client.delete("/api/documents/$firstId") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, deleted.status, deleted.bodyAsText())
            val original = File(root, firstPath)
            val trashed = File(root, ".trash/$firstPath")
            assertFalse(original.exists(), "the delete moved the original file out of place")
            assertTrue(trashed.exists(), "into the trash")

            // The stored name is "<type>_<date>_<hash4>", so the same bytes on the same day get the
            // deleted row's file_path, and the unique key on documents.file_path refuses the insert.
            val sameDay = upload(client, token, "plain-scan.pdf")
            assumeTrue(currentTimeStamp().date == dayOfFirstUpload, "the uploads straddled midnight; the same-day leg does not apply")
            // PINNED DEFECT (today: 500; intended 201, the dedupe ignores the deleted row) — flip when fixed.
            // Cause: documents_file_path_unique violation on the deleted row's path.
            assertEquals(HttpStatusCode.InternalServerError, sameDay.status, sameDay.bodyAsText())
            assertEquals(1L, db.sql.long("SELECT count(*) FROM documents"), "the refused insert left no row")
            // PINNED DEFECT (today: the file is copied before the insert, so the refused upload leaves it
            // behind at the deleted row's path; intended: no file without a row) — flip when fixed.
            assertTrue(original.exists(), "the refused upload's file is at ${original.path}")
            assertContentEquals(fixture("plain-scan.pdf"), original.readBytes(), "and it is the re-uploaded bytes")
            assertTrue(trashed.exists(), "the deleted original is still in the trash")

            // Moved aside, as a row and a file from an earlier day would be: now only the dedupe decides.
            assertTrue(original.delete())
            repository.rows.update("documents", mapOf("file_path" to "RECHNUNG/2026-01/deleted-earlier.pdf"), mapOf("id" to firstId))
            val again = upload(client, token, "plain-scan.pdf")
            assertEquals(HttpStatusCode.Created, again.status, again.bodyAsText())
            val againId = again.body<DocumentDto.DocumentResponseDto>().id
            assertTrue(againId != firstId, "a new row, not the reactivated old one")
            assertFalse(row(firstId).isActive)
            assertTrue(row(againId).isActive)
        }
    }

    @Test
    fun `soft delete and reactivate flip is_active and stamp updated_at`() {
        withApp { _, root ->
            val relative = "2026/03/lifecycle.pdf"
            val stored =
                File(root, relative).apply {
                    parentFile.mkdirs()
                    writeBytes("%PDF-1.4 lifecycle".toByteArray())
                }
            val id = document("lifecycle.pdf", filePath = relative)
            assertNull(row(id).updatedAt, "a fresh row has no updated_at")

            runBlocking { service().permanentlyDeleteDocument(id) }
            val afterDelete = row(id)
            assertFalse(afterDelete.isActive)
            val deletedAt = assertNotNull(afterDelete.updatedAt, "delete stamps updated_at")
            assertFalse(stored.exists(), "the file moved out of place")
            assertTrue(File(root, ".trash/$relative").exists(), "into the trash")

            runBlocking { service().reactivateDocument(id) }
            val afterReactivate = row(id)
            assertTrue(afterReactivate.isActive)
            val reactivatedAt = assertNotNull(afterReactivate.updatedAt, "reactivate stamps updated_at")
            assertTrue(reactivatedAt >= deletedAt)
            assertTrue(stored.exists(), "the file is back in place")

            val missing = 987_654L
            val onDelete = assertFailsWith<PosException> { runBlocking { service().permanentlyDeleteDocument(missing) } }
            assertEquals(HttpStatusCode.NotFound, onDelete.httpStatus)
            val onReactivate = assertFailsWith<PosException> { runBlocking { service().reactivateDocument(missing) } }
            assertEquals(HttpStatusCode.NotFound, onReactivate.httpStatus)
        }
    }

    @Test
    fun `updateMetadata replaces metadata_json and an unknown id is a 404`() {
        withApp { _, _ ->
            val id = document("meta.pdf")
            repository.write { repository.repository<DocumentRecordRepository>().updateMetadataJson(id, """{"old":true}""") }

            val response = runBlocking { service().updateMetadata(id, """{"new":1}""") }
            assertEquals(id, response.id)
            val stored = row(id)
            assertEquals("""{"new":1}""", stored.metadataJson)
            assertNotNull(stored.updatedAt)
            assertEquals("NONE", stored.processingStatus, "a metadata write leaves the processing status alone")

            val missing = assertFailsWith<PosException> { runBlocking { service().updateMetadata(987_654L, "{}") } }
            assertEquals(HttpStatusCode.NotFound, missing.httpStatus)
            assertEquals("Document with id=987654 not found", missing.message)
        }
    }

    @Test
    fun `storage statistics count active documents per type and sum their sizes`() {
        withApp { _, _ ->
            document("a.pdf", "INVOICE", 10)
            document("b.pdf", "BANK_STATEMENT", 20)
            document("c.pdf", "CONTRACTS", 30)
            document("d.pdf", "EIGENBELEG", 40)
            document("e.pdf", "ZBON_REPORT", 50)
            document("f.pdf", "OUTGOING_INVOICE", 60)
            document("g.pdf", "Quittungen", 70)
            val inactive = document("h.pdf", "INVOICE", 5000)
            repository.softDelete(inactive)

            val stats = runBlocking { service().getStorageStatistics() }
            assertEquals(
                DocumentDto.DocumentStorageStatisticsDto(
                    totalDocuments = 7,
                    invoiceCount = 1,
                    bankStatementCount = 1,
                    contractsCount = 1,
                    // OUTGOING_INVOICE is not in the standard-type list, so it counts as custom.
                    customCount = 2,
                    totalStorageBytes = 280,
                    formattedTotalStorage = "280 B",
                ),
                stats,
            )
        }
    }

    @Test
    @Suppress("ktlint:standard:max-line-length")
    fun `updating bank statement metadata creates the row when absent, keeps the currency when none is given, clears transactions_json and stamps the document`() {
        withApp { _, _ ->
            val existing = document("auszug-1.pdf", "BANK_STATEMENT")
            repository.bankStatementMetadata(
                existing,
                bankName = "Alte Bank",
                closingBalance = BigDecimal("5.00"),
                currency = "USD",
                transactionsJson = """[{"description":"x","amount":"1.00"}]""",
            )

            runBlocking {
                service().updateBankStatementMetadata(
                    existing,
                    DocumentDto.UpdateBankStatementMetadataRequestDto(
                        bankName = "Neue Bank",
                        statementNumber = "7",
                        closingBalance = "100.005",
                    ),
                )
            }
            run {
                val meta = bankMeta(existing)
                assertEquals("Neue Bank", meta.bankName)
                assertEquals("7", meta.statementNumber)
                assertEquals("USD", meta.currency, "no currency given keeps the stored one")
                assertNull(meta.transactionsJson, "every update overwrites transactions_json with null")
                assertEquals(BigDecimal("100.01"), meta.closingBalance)
            }
            assertNotNull(row(existing).updatedAt, "the document is stamped")
            assertEquals("NONE", row(existing).processingStatus, "and its processing status is left alone")

            val fresh = document("auszug-2.pdf", "BANK_STATEMENT")
            runBlocking {
                service().updateBankStatementMetadata(fresh, DocumentDto.UpdateBankStatementMetadataRequestDto(bankName = "Sparkasse"))
            }
            run {
                val meta = bankMeta(fresh)
                assertEquals("Sparkasse", meta.bankName)
                assertEquals("EUR", meta.currency, "a created row takes the default currency")
            }
            assertNotNull(row(fresh).updatedAt)
            assertEquals("NONE", row(fresh).processingStatus)
        }
    }

    @Test
    fun `an upload declared BANK_STATEMENT with bank fields writes the legacy row`() {
        withApp { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val response =
                upload(
                    client,
                    token,
                    "plain-scan.pdf",
                    fileType = "BANK_STATEMENT",
                    fields =
                        mapOf(
                            "bankName" to "Volksbank Mitte",
                            "statementNumber" to "12",
                            "iban" to "DE89370400440532013000",
                            "statementDate" to "2026-03-31",
                            "closingBalance" to "250.50",
                            "currency" to "EUR",
                        ),
                )
            assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
            val id = response.body<DocumentDto.DocumentResponseDto>().id

            run {
                val meta = bankMeta(id)
                assertEquals("Volksbank Mitte", meta.bankName)
                assertEquals("12", meta.statementNumber)
                assertEquals("DE89370400440532013000", meta.iban)
                assertEquals(LocalDateTime(2026, 3, 31, 0, 0), meta.statementDate)
                assertEquals(BigDecimal("250.50"), meta.closingBalance)
                assertEquals("EUR", meta.currency)
                assertNull(meta.transactionsJson)
                assertEquals(0L, db.sql.long("SELECT count(*) FROM document_invoice_metadata"), "the upload writes no legacy invoice row")
            }
        }
    }
}
