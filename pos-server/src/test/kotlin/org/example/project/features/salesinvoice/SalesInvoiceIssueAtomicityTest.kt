package org.example.project.features.salesinvoice

import kotlinx.coroutines.runBlocking
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.salesinvoice.SalesInvoiceDto
import org.example.project.core.domain.enums.salesinvoice.EInvoiceFormatPreference
import org.example.project.core.domain.enums.salesinvoice.SalesInvoiceStatus
import org.example.project.core.error.PosErrorCode
import org.example.project.features.salesinvoice.domain.service.SalesInvoiceService
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import org.koin.dsl.module
import org.slf4j.LoggerFactory
import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.measureTime

/**
 * Issue and cancel are all-or-nothing: a failure anywhere after the §14 number is drawn (here: the
 * archive cannot be written) leaves the invoice as it was, no document row, and the number
 * unconsumed — and no ISSUED invoice ever lacks its archived document.
 *
 * Characterises today's one-transaction issue before it moves onto records. The service comes from
 * the running application's Koin, the debtor is seeded with table inserts and every check reads the
 * tables with plain SQL (on TestDb since step 5 S4f), so the move cannot change this file.
 */
@Tag("testdb")
@DisplayName("Sales invoice issue and cancel are atomic")
class SalesInvoiceIssueAtomicityTest {
    private val logger = LoggerFactory.getLogger(SalesInvoiceIssueAtomicityTest::class.java)

    /** The document storage root every configuration consumer sees; a test may point it somewhere unwritable. */
    private class Storage(
        @Volatile var root: File,
    )

    private fun service(): SalesInvoiceService = GlobalContext.get().get()

    private lateinit var db: TestDbScope

    private fun scenario(check: (Storage, File, UUID) -> Unit) {
        val good = Files.createTempDirectory("sales-invoice-atomicity").toFile()
        val storage = Storage(good)
        val config =
            object : IShopConfigurationManager by ShopConfigurationManager {
                override suspend fun getDocumentStoragePath(): String = storage.root.absolutePath
            }
        try {
            testDbApp(
                setupData = { scope ->
                    db = scope
                    scope.seed.shop()
                },
                overrides = listOf(module { single<IShopConfigurationManager> { config } }),
            ) { _, scope ->
                val issuer = scope.seed.admin(employeeNumber = "ATOM01", username = "atomic").id
                check(storage, good, issuer)
            }
        } finally {
            good.deleteRecursively()
        }
    }

    /** A path below a regular file: no directory can ever be created there. */
    private fun unwritableBelow(good: File): File {
        val blocker = File(good, "blocker").apply { writeText("not a directory") }
        return File(blocker, "documents")
    }

    private fun request(
        debtorId: Long? = null,
        withAddress: Boolean = true,
    ) = SalesInvoiceDto.CreateStandaloneRequestDto(
        debtorId = debtorId,
        buyerName = "Musterfirma GmbH",
        buyerStreet = "Industriestr. 5".takeIf { withAddress },
        buyerZip = "10117".takeIf { withAddress },
        buyerCity = "Berlin".takeIf { withAddress },
        buyerCountry = "DE",
        serviceDate = "2026-08-16T10:00:00",
        paymentTermsText = "Zahlbar innerhalb von 14 Tagen",
        revenueAccountNo = "8400",
        lines =
            listOf(
                SalesInvoiceDto.StandaloneLineInputDto(
                    itemName = "Raummiete",
                    quantity = "1",
                    grossUnitPrice = "119.00",
                    vatRate = "19.00",
                ),
            ),
    )

    private fun draft(request: SalesInvoiceDto.CreateStandaloneRequestDto = request()): Long =
        runBlocking { service().createStandaloneAsDto(request, createdBy = null) }.id

    /** A ZUGFeRD debtor with its party, as rows (the historic fixture's normalized name and revenue account). */
    private fun zugferdDebtor(): Long {
        val shopId = db.sql.long("SELECT min(shop_id) FROM shop_info")
        val partner =
            db.seed.rows.insert(
                "business_partner",
                "shop_id" to shopId,
                "name" to "Musterfirma GmbH",
                "normalized_name" to "musterfirma gmbh",
                "created_at" to currentTimeStamp(),
            )
        return db.seed.rows.insert(
            "debtor",
            "shop_id" to shopId,
            "partner_id" to partner,
            "default_revenue_account_no" to "8400",
            "einvoice_format" to EInvoiceFormatPreference.ZUGFERD,
            "created_at" to currentTimeStamp(),
        )
    }

    private data class Row(
        val status: SalesInvoiceStatus,
        val number: String?,
        val documentId: Long?,
    )

    private fun row(id: Long): Row =
        db.sql.rows("SELECT status, invoice_number, document_id FROM sales_invoice WHERE id = ?", id).single().let {
            Row(SalesInvoiceStatus.valueOf(it["status"] as String), it["invoice_number"] as String?, it["document_id"] as Long?)
        }

    private fun documentCount(): Long = db.sql.long("SELECT count(*) FROM documents")

    private fun salesInvoiceCount(): Long = db.sql.long("SELECT count(*) FROM sales_invoice")

    private fun creditNotesOf(id: Long): Long = db.sql.long("SELECT count(*) FROM sales_invoice WHERE preceding_sales_invoice_id = ?", id)

    private fun issuedWithoutDocument(): Long =
        db.sql.long("SELECT count(*) FROM sales_invoice WHERE status = ? AND document_id IS NULL", SalesInvoiceStatus.ISSUED)

    /** The failure must be the archive's, not a 4xx refusal that would stop the call before anything was drawn. */
    private fun assertNotARefusal(failure: Throwable) {
        val status = (failure as? PosException)?.httpStatus?.value ?: return
        assertTrue(status >= 500, "expected the storage failure, got a refusal: $status ${failure.message}")
    }

    private fun suffix(number: String?): Int = assertNotNull(number).substringAfterLast('-').toInt()

    @Test
    fun `a storage failure while archiving leaves the invoice DRAFT, no document, and the number unconsumed`() =
        scenario { storage, good, issuer ->
            val id = draft()
            val documentsBefore = documentCount()
            storage.root = unwritableBelow(good)

            assertNotARefusal(assertFails { runBlocking { service().issueAsDto(id, issuer) } })

            val after = row(id)
            assertEquals(SalesInvoiceStatus.DRAFT, after.status, "a failed issue must leave the draft a draft")
            assertNull(after.number, "a failed issue must not keep a §14 number")
            assertNull(after.documentId, "a failed issue links no document")
            assertEquals(documentsBefore, documentCount(), "a failed issue writes no document row")

            storage.root = good
            val issued = runBlocking { service().issueAsDto(id, issuer) }
            assertEquals(1, suffix(issued.invoiceNumber), "the failed draw was returned: ${issued.invoiceNumber}")
            assertTrue(issued.invoiceNumber!!.endsWith("-00001"), issued.invoiceNumber)
        }

    @Test
    fun `a storage failure while archiving the Gutschrift leaves the original ISSUED, no Gutschrift, and the number unconsumed`() =
        scenario { storage, good, issuer ->
            val id = draft()
            val original = runBlocking { service().issueAsDto(id, issuer) }
            val invoicesBefore = salesInvoiceCount()
            val documentsBefore = documentCount()
            storage.root = unwritableBelow(good)

            assertNotARefusal(assertFails { runBlocking { service().cancelAsDto(id, issuer, "Fehlbuchung") } })

            val after = row(id)
            assertEquals(SalesInvoiceStatus.ISSUED, after.status, "a failed cancel must leave the original ISSUED")
            assertEquals(original.invoiceNumber, after.number)
            assertEquals(0, creditNotesOf(id), "a failed cancel leaves no Gutschrift row")
            assertEquals(invoicesBefore, salesInvoiceCount())
            assertEquals(documentsBefore, documentCount(), "a failed cancel writes no document row")

            storage.root = good
            runBlocking { service().cancelAsDto(id, issuer, "Fehlbuchung") }
            assertEquals(SalesInvoiceStatus.CANCELLED, row(id).status)
            val creditNoteNumber = db.sql.string("SELECT invoice_number FROM sales_invoice WHERE preceding_sales_invoice_id = ?", id)
            assertEquals(
                suffix(original.invoiceNumber) + 1,
                suffix(creditNoteNumber),
                "the Gutschrift takes the number after the original; the failed draw left no gap",
            )
        }

    @Test
    fun `a ZUGFeRD-invalid invoice is refused before the number`() =
        scenario { _, _, issuer ->
            val debtor = zugferdDebtor()
            val first = runBlocking { service().issueAsDto(draft(request(debtor)), issuer) }
            val invalid = draft(request(debtor, withAddress = false))
            val documentsBefore = documentCount()

            val error = assertFailsWith<PosException> { runBlocking { service().issueAsDto(invalid, issuer) } }

            assertEquals(PosErrorCode.SALES_INVOICE_EINVOICE_INVALID, error.code)
            assertEquals(422, error.httpStatus.value)
            assertEquals(Row(SalesInvoiceStatus.DRAFT, null, null), row(invalid))
            assertEquals(documentsBefore, documentCount())
            val next = runBlocking { service().issueAsDto(draft(request(debtor)), issuer) }
            assertEquals(suffix(first.invoiceNumber) + 1, suffix(next.invoiceNumber), "the refused issue drew no number")
        }

    @Test
    fun `no issued invoice lacks a document after an issue and a cancel`() =
        scenario { _, _, issuer ->
            val kept = runBlocking { service().issueAsDto(draft(), issuer) }
            val cancelled = runBlocking { service().issueAsDto(draft(), issuer) }
            runBlocking { service().cancelAsDto(cancelled.id, issuer, "Doppelt erfasst") }

            assertNotNull(row(kept.id).documentId)
            assertNotNull(row(cancelled.id).documentId)
            assertNotNull(
                db.sql.rows("SELECT document_id FROM sales_invoice WHERE preceding_sales_invoice_id = ?", cancelled.id).single()["document_id"],
                "the Gutschrift is archived too",
            )
            assertEquals(0L, issuedWithoutDocument(), "SELECT COUNT(*) … status = 'ISSUED' AND document_id IS NULL")
        }

    /** Logged, not asserted: the baseline for the SQLite writer-lock note (one plain, one ZUGFeRD issue). */
    @Test
    fun `record the wall time of a plain and a ZUGFeRD issue`() =
        scenario { _, _, issuer ->
            runBlocking { service().issueAsDto(draft(), issuer) } // warm-up: font and template loading
            val plainDraft = draft()
            val plain = measureTime { runBlocking { service().issueAsDto(plainDraft, issuer) } }
            val zugferdDraft = draft(request(zugferdDebtor()))
            val zugferd = measureTime { runBlocking { service().issueAsDto(zugferdDraft, issuer) } }
            logger.info("SalesInvoiceIssueAtomicityTest: issue wall time plain={} zugferd={}", plain, zugferd)
            println("SalesInvoiceIssueAtomicityTest issue wall time: plain=$plain zugferd=$zugferd")
        }
}
