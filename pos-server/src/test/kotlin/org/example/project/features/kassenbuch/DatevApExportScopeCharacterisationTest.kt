package org.example.project.features.kassenbuch

import kotlinx.datetime.LocalDateTime
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.features.document.domain.repository.VatBreakdownRow
import org.example.project.features.kassenbuch.domain.service.DatevApExportService
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.ClosingDocuments
import org.example.project.testutils.seed.closing.fiscalRows
import org.example.project.testutils.seed.firstShop
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import org.koin.core.module.Module
import org.koin.dsl.module
import java.io.File
import java.math.BigDecimal
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * Characterisation of the DATEV AP (Eingangsrechnungen) export's **scope**, attachments and
 * statistics, taken before the export moves onto `:platform-db`. `DatevApExportModelMigrationTest`
 * pins the XML of two in-scope invoices against the golden file; nothing pinned which invoices are
 * in scope, which Belege travel as PDFs, or the pre-flight statistics.
 *
 * Scope (period 2026-03-01..2026-03-31): an issue date from `00:00` of the first day to `23:59:59`
 * of the last (one second earlier, and a NULL issue date, are out); an invoice on a soft-deleted
 * Beleg is out, one with no Beleg at all (a bare XRechnung) is in; both halves of a Storno pair are
 * out, also when the other half lies outside the period; an invoice whose Beleg is linked to a
 * Kassenbuch entry is out unless `excludeKassenbuchLinked = false`.
 */
@DisplayName("DATEV AP export — scope, attachments and statistics (characterisation)")
@Tag("testdb")
class DatevApExportScopeCharacterisationTest {
    private lateinit var db: TestDbScope

    private companion object {
        const val START_DATE = "2026-03-01"
        const val END_DATE = "2026-03-31"
    }

    private val repo by lazy { ClosingDocuments(db.seed) }
    private lateinit var adminId: UUID

    private fun service(): DatevApExportService = GlobalContext.get().get()

    private fun setup() {
        db.seed.shop()
        adminId = db.seed.admin().id
    }

    private fun document(
        filename: String,
        filePath: String = "/nonexistent/$filename",
    ): Long =
        repo
            .create(
                filename = filename,
                fileType = "INVOICE",
                filePath = filePath,
                fileSize = 1_024L,
                uploadedAt = currentTimeStamp(),
                uploadedBy = adminId,
                contentHash = "hash-$filename-${System.nanoTime()}",
                mediaType = "application/pdf",
            ).id

    /** An invoice whose one 19 % VAT row sums to [gross]; `vat = null` writes no breakdown at all. */
    private fun invoice(
        documentId: Long?,
        number: String?,
        issueDate: LocalDateTime?,
        gross: String,
        vat: Pair<String, String>? = null,
    ): Long {
        val invoice =
            repo.createInvoice(
                sourceDocumentId = documentId,
                invoiceNumber = number,
                issueDate = issueDate,
                currency = "EUR",
                sellerName = "Lieferant ${number ?: "ohne Nummer"} GmbH",
                taxInclusiveTotal = BigDecimal(gross),
            )
        vat?.let { (taxable, amount) ->
            repo.replaceVatBreakdown(
                invoice.id,
                listOf(VatBreakdownRow("S", BigDecimal("19.00"), BigDecimal(taxable), BigDecimal(amount))),
            )
        }
        return invoice.id
    }

    /** A Kassenbuch entry pointing at [documentId], built as `KassenbuchServiceReplaceDocumentTest` builds it. */
    private fun linkToKassenbuch(documentId: Long) {
        val shop = db.seed.firstShop()
        db.fiscalRows.kassenbuchHeader(
            shopId = shop.shopId,
            cashBookId = db.seed.fiscalBook(shop.shopId).id,
            employeeId = adminId,
            entryType = KassenbuchEntryType.CASH_SALE,
            belegNr = "2026-03-0001",
            belegDatum = "14.03.2026",
            belegtext = "Barkauf",
            waehrung = "EUR",
            totalAmount = BigDecimal("77.0000"),
            currentBalance = BigDecimal("77.0000"),
            tseSigningStatus = TseSigningStatus.SIGNED,
            linkedDocumentId = documentId,
            isLocked = false,
            createdAt = currentTimeStamp(),
        )
    }

    /** A STORNO correction of [precedingNumber] on the same Beleg, as `InvoiceCancellationServiceImpl` shapes one. */
    private fun correction(
        documentId: Long,
        precedingNumber: String,
        issueDate: LocalDateTime,
        gross: String,
    ) {
        repo.createInvoice(
            sourceDocumentId = documentId,
            extractionSource = "STORNO",
            invoiceNumber = null,
            issueDate = issueDate,
            currency = "EUR",
            invoiceTypeCode = "381",
            precedingInvoiceReference = precedingNumber,
            sellerName = "Lieferant $precedingNumber GmbH",
            taxInclusiveTotal = BigDecimal(gross),
        )
    }

    /** The id of the bare (Beleg-less, number-less) invoice, which exports as `DOC-<its id>`. */
    private fun seedScope(): Long =
        run {
            invoice(document("start.pdf"), "AP-START", LocalDateTime(2026, 3, 1, 0, 0), "1000.10", "840.42" to "159.68")
            invoice(document("ende.pdf"), "AP-ENDE", LocalDateTime(2026, 3, 31, 23, 59, 59), "200.00", "168.07" to "31.93")
            invoice(document("april.pdf"), "AP-APRIL", LocalDateTime(2026, 4, 1, 0, 0), "999.00", "839.50" to "159.50")

            val deleted = document("geloescht.pdf")
            invoice(deleted, "AP-GELOESCHT", LocalDateTime(2026, 3, 10, 0, 0), "999.00", "839.50" to "159.50")
            repo.setActive(deleted, false)

            val bare = invoice(null, null, LocalDateTime(2026, 3, 11, 0, 0), "20.0050")

            val cancelled = document("storniert.pdf")
            invoice(cancelled, "AP-STORNIERT", LocalDateTime(2026, 3, 12, 0, 0), "50.00", "42.02" to "7.98")
            correction(cancelled, "AP-STORNIERT", LocalDateTime(2026, 3, 13, 0, 0), "-50.00")

            // Cancelled after the period: the correction lies outside the scope and still takes the
            // original out, so the Storno rule must look beyond the period's rows.
            val cancelledLater = document("spaetstorno.pdf")
            invoice(cancelledLater, "AP-SPAETSTORNO", LocalDateTime(2026, 3, 15, 0, 0), "60.00", "50.42" to "9.58")
            correction(cancelledLater, "AP-SPAETSTORNO", LocalDateTime(2026, 4, 2, 0, 0), "-60.00")

            // The mirror: the original lies before the period, its correction inside it.
            val cancelledEarlier = document("februar.pdf")
            invoice(cancelledEarlier, "AP-FEBRUAR", LocalDateTime(2026, 2, 20, 0, 0), "70.00", "58.82" to "11.18")
            correction(cancelledEarlier, "AP-FEBRUAR", LocalDateTime(2026, 3, 16, 0, 0), "-70.00")

            // One second before the period, and no issue date at all.
            invoice(document("vortag.pdf"), "AP-VORTAG", LocalDateTime(2026, 2, 28, 23, 59, 59), "999.00", "839.50" to "159.50")
            invoice(document("ohne-datum.pdf"), "AP-OHNE-DATUM", null, "999.00", "839.50" to "159.50")

            val cashPaid = document("kasse.pdf")
            invoice(cashPaid, "AP-KASSE", LocalDateTime(2026, 3, 14, 0, 0), "77.00", "64.71" to "12.29")
            linkToKassenbuch(cashPaid)
            bare
        }

    private fun zipEntries(bytes: ByteArray): List<Pair<String, ByteArray>> =
        ZipInputStream(bytes.inputStream()).use { zip ->
            generateSequence { zip.nextEntry }
                .map { entry -> (entry.name to zip.readBytes()).also { zip.closeEntry() } }
                .toList()
        }

    private fun exportedInvoiceIds(bytes: ByteArray): Set<String> {
        val invoiceId = Regex("<invoiceId>([^<]+)</invoiceId>")
        return zipEntries(bytes)
            .filter { (name, _) -> name.startsWith("Rechnungsdaten_") }
            .flatMap { (_, content) -> invoiceId.findAll(content.toString(Charsets.UTF_8)).map { it.groupValues[1] } }
            .toSet()
    }

    @Test
    fun `the period, the active Beleg, the Storno pair and the Kassenbuch link decide what is exported`() {
        testDbApp(setupData = {
            db = it
            setup()
        }) { _, _ ->
            val bareId = seedScope()

            val byDefault = service().exportTransient(START_DATE, END_DATE, adminId, excludeKassenbuchLinked = true)
            assertEquals(setOf("AP-START", "AP-ENDE", "DOC-$bareId"), exportedInvoiceIds(byDefault.bytes))

            val withKassenbuch = service().exportTransient(START_DATE, END_DATE, adminId, excludeKassenbuchLinked = false)
            assertEquals(setOf("AP-START", "AP-ENDE", "DOC-$bareId", "AP-KASSE"), exportedInvoiceIds(withKassenbuch.bytes))
        }
    }

    @Test
    fun `a stored Beleg travels as its PDF and a missing file is skipped`() {
        val root = File(System.getProperty("java.io.tmpdir"), "datev-ap-scope-${System.nanoTime()}").also { it.mkdirs() }
        val storage: Module =
            module {
                single<IShopConfigurationManager> {
                    object : IShopConfigurationManager by ShopConfigurationManager {
                        override suspend fun getDocumentStoragePath(): String = root.absolutePath
                    }
                }
            }
        try {
            val zeta = "INVOICE/2026-03/zeta-beleg.pdf"
            val alpha = "INVOICE/2026-03/alpha-beleg.pdf"
            val zetaBytes = "%PDF-1.4 zeta".toByteArray()
            val alphaBytes = "%PDF-1.4 alpha, a different body".toByteArray()
            File(root, zeta).apply { parentFile.mkdirs() }.writeBytes(zetaBytes)
            File(root, alpha).apply { parentFile.mkdirs() }.writeBytes(alphaBytes)

            testDbApp(setupData = {
                db = it
                setup()
            }, overrides = listOf(storage)) { _, _ ->
                run {
                    // Seeded zeta first, so the attachment order is the ZIP's, not the seed order.
                    invoice(document("zeta-beleg.pdf", zeta), "AP-ZETA", LocalDateTime(2026, 3, 5, 0, 0), "119.00", "100.00" to "19.00")
                    invoice(document("alpha-beleg.pdf", alpha), "AP-ALPHA", LocalDateTime(2026, 3, 6, 0, 0), "238.00", "200.00" to "38.00")
                    invoice(
                        document("fehlt-beleg.pdf", "INVOICE/2026-03/fehlt-beleg.pdf"),
                        "AP-FEHLT",
                        LocalDateTime(2026, 3, 7, 0, 0),
                        "59.50",
                        "50.00" to "9.50",
                    )
                }

                val entries = zipEntries(service().exportTransient(START_DATE, END_DATE, adminId, excludeKassenbuchLinked = true).bytes)

                assertEquals(
                    listOf(
                        "document.xml",
                        "Rechnungsdaten_RE_AP-ALPHA.xml",
                        "Rechnungsdaten_RE_AP-FEHLT.xml",
                        "Rechnungsdaten_RE_AP-ZETA.xml",
                        "alpha-beleg.pdf",
                        "zeta-beleg.pdf",
                    ),
                    entries.map { it.first },
                    "the missing Beleg is booked but travels without a PDF",
                )
                val pdfs = entries.toMap()
                assertContentEquals(alphaBytes, pdfs.getValue("alpha-beleg.pdf"))
                assertContentEquals(zetaBytes, pdfs.getValue("zeta-beleg.pdf"))
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `the statistics count, sum and flag missing numbers over the same scope`() {
        testDbApp(setupData = {
            db = it
            setup()
        }) { _, _ ->
            seedScope()

            val byDefault = service().getApExportStatistics(START_DATE, END_DATE, excludeKassenbuchLinked = true)
            assertEquals(3, byDefault.totalInvoices)
            // 1000.10 + 200.00 + 20.0050, rounded HALF_UP to cents, German grouping and decimal comma.
            assertEquals("1.220,11", byDefault.totalAmount)
            assertEquals(1, byDefault.missingMetadataCount, "the bare invoice has no number; the number-less corrections are out of scope")

            val withKassenbuch = service().getApExportStatistics(START_DATE, END_DATE, excludeKassenbuchLinked = false)
            assertEquals(4, withKassenbuch.totalInvoices)
            assertEquals("1.297,11", withKassenbuch.totalAmount)
            assertEquals(1, withKassenbuch.missingMetadataCount)
        }
    }
}
