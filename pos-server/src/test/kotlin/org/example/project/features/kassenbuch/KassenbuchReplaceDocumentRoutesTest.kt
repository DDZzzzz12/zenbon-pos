package org.example.project.features.kassenbuch

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.http.content.*
import kotlinx.serialization.json.Json
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.features.document.domain.models.DocumentRecord
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.setup.domain.models.ShopInfoRecord
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.ClosingDocuments
import org.example.project.testutils.seed.closing.fiscalRows
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

@DisplayName("Kassenbuch PUT /entries/{headerId}/replace-document")
@Tag("testdb")
class KassenbuchReplaceDocumentRoutesTest {
    private lateinit var db: TestDbScope

    private fun seedDocument(
        filename: String,
        uploader: org.example.project.features.employee.domain.models.EmployeeRecord,
    ): DocumentRecord =
        run {
            ClosingDocuments(db.seed).create(
                filename = filename,
                fileType = "INVOICE",
                filePath = "/tmp/test/$filename",
                fileSize = 1024L,
                uploadedAt = currentTimeStamp(),
                uploadedBy = uploader.id,
                contentHash = "hash-$filename",
                mediaType = "application/pdf",
            )
        }

    private fun seedHeader(
        shop: org.example.project.features.setup.domain.models.ShopInfoRecord,
        employee: org.example.project.features.employee.domain.models.EmployeeRecord,
        linked: DocumentRecord?,
        isLocked: Boolean = false,
    ): Long =
        run {
            db.fiscalRows.kassenbuchHeader(
                shopId = shop.shopId,
                cashBookId = db.seed.fiscalBook(shop.shopId).id,
                employeeId = employee.id,
                entryType = KassenbuchEntryType.CASH_SALE,
                belegNr = "2026-04-0001",
                belegDatum = "13.04.2026",
                belegtext = "Route test entry",
                waehrung = "EUR",
                totalAmount = BigDecimal("10.0000"),
                currentBalance = BigDecimal("10.0000"),
                tseSigningStatus = TseSigningStatus.SIGNED,
                linkedDocumentId = linked?.id,
                isLocked = isLocked,
                createdAt = currentTimeStamp(),
            )
        }

    @Test
    fun `PUT replace-document as manager returns 200 and updated detail`() {
        var headerId = 0L
        var oldDocId = 0L
        var newDocId = 0L
        testDbApp(
            setupData = {
                db = it
                val shop = db.seed.shop()
                val manager = db.seed.manager()
                val oldDoc = seedDocument("old.pdf", manager)
                val newDoc = seedDocument("new.pdf", manager)
                val header = seedHeader(shop, manager, linked = oldDoc)
                headerId = header
                oldDocId = oldDoc.id
                newDocId = newDoc.id
            },
        ) { client, _ ->
            val token = TestAuthHelper.loginAs(client, "manager")
            val response =
                client.put("/api/v1/kassenbuch/entries/$headerId/replace-document") {
                    bearerAuth(token)
                    setBody(TextContent("""{"newDocumentId": $newDocId}""", ContentType.Application.Json))
                }
            assertEquals(HttpStatusCode.OK, response.status)

            // Body is a KassenbuchGroupedDetailDto pointing at the new document
            val json = Json { ignoreUnknownKeys = true }
            val detail = json.decodeFromString<KassenbuchDto.KassenbuchGroupedDetailDto>(response.bodyAsText())
            assertEquals(headerId, detail.headerId)
            assertNotNull(detail.linkedDocument, "Response should include linked document")
            assertEquals(newDocId, detail.linkedDocument!!.id)

            // Soft-replace invariant: old Document row still exists for audit
            run {
                val oldReloaded = ClosingDocuments(db.seed).find(oldDocId)
                assertNotNull(oldReloaded, "Old document row must still exist after replace")
            }
        }
    }

    @Test
    fun `PUT replace-document as cashier returns 403`() {
        var headerId = 0L
        var newDocId = 0L
        testDbApp(
            setupData = {
                db = it
                val shop = db.seed.shop()
                val manager = db.seed.manager()
                db.seed.cashier()
                val oldDoc = seedDocument("old.pdf", manager)
                val newDoc = seedDocument("new.pdf", manager)
                val header = seedHeader(shop, manager, linked = oldDoc)
                headerId = header
                newDocId = newDoc.id
            },
        ) { client, _ ->
            val token = TestAuthHelper.loginAsCashier(client)
            val response =
                client.put("/api/v1/kassenbuch/entries/$headerId/replace-document") {
                    bearerAuth(token)
                    setBody(TextContent("""{"newDocumentId": $newDocId}""", ContentType.Application.Json))
                }
            assertEquals(HttpStatusCode.Forbidden, response.status)
        }
    }

    @Test
    fun `PUT replace-document on locked header returns 422`() {
        var headerId = 0L
        var newDocId = 0L
        testDbApp(
            setupData = {
                db = it
                val shop = db.seed.shop()
                val manager = db.seed.manager()
                val oldDoc = seedDocument("old.pdf", manager)
                val newDoc = seedDocument("new.pdf", manager)
                val header = seedHeader(shop, manager, linked = oldDoc, isLocked = true)
                headerId = header
                newDocId = newDoc.id
            },
        ) { client, _ ->
            val token = TestAuthHelper.loginAs(client, "manager")
            val response =
                client.put("/api/v1/kassenbuch/entries/$headerId/replace-document") {
                    bearerAuth(token)
                    setBody(TextContent("""{"newDocumentId": $newDocId}""", ContentType.Application.Json))
                }
            assertEquals(HttpStatusCode.UnprocessableEntity, response.status)
        }
    }

    @Test
    fun `PUT replace-document with unknown header returns 422`() {
        testDbApp(
            setupData = {
                db = it
                val manager = db.seed.manager()
                seedDocument("new.pdf", manager)
            },
        ) { client, _ ->
            val token = TestAuthHelper.loginAs(client, "manager")
            val response =
                client.put("/api/v1/kassenbuch/entries/999999/replace-document") {
                    bearerAuth(token)
                    setBody(TextContent("""{"newDocumentId": 1}""", ContentType.Application.Json))
                }
            assertEquals(HttpStatusCode.NotFound, response.status)
        }
    }
}
