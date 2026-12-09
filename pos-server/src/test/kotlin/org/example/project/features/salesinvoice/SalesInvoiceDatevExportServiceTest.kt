package org.example.project.features.salesinvoice

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.salesinvoice.SalesInvoiceDto
import org.example.project.core.domain.enums.salesinvoice.RevenueOrigin
import org.example.project.core.domain.enums.salesinvoice.SalesInvoiceStatus
import org.example.project.core.error.PosErrorCode
import org.example.project.features.datevexportlog.domain.models.DatevExportType
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.salesinvoice.domain.service.SalesInvoiceDatevExportService
import org.example.project.features.salesinvoice.domain.service.SalesInvoiceService
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.firstShop
import org.example.project.testutils.seed.invoicing.invoicingTestApp
import org.example.project.testutils.seed.invoicing.salesInvoices
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.util.zip.ZipInputStream
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Task 5 of slice 4d: the DATEV Debitoren (accountsReceivableLedger) export service — it selects only
 * STANDALONE invoices, blocks the whole export on any unresolvable account (preflight gate, never a
 * partial ZIP), and records the run.
 *
 * On TestDb since step 5 S4j: the raw rows are row-builder writes, reads are plain SQL, issuing archives into a temp
 * storage directory.
 */
@Tag("testdb")
@DisplayName("The DATEV AR export service")
class SalesInvoiceDatevExportServiceTest {
    private val start = "2020-01-01"
    private val end = "2100-01-01"

    private fun invoices(): SalesInvoiceService = GlobalContext.get().get()

    private fun arExport(): SalesInvoiceDatevExportService = GlobalContext.get().get()

    /** Creates + issues a STANDALONE invoice and returns its id. */
    private fun issuedStandalone(
        admin: EmployeeRecord,
        buyerName: String,
        gross: String,
        rate: String = "19.00",
    ): Long {
        val id =
            runBlocking {
                invoices()
                    .createStandaloneAsDto(
                        request =
                            SalesInvoiceDto.CreateStandaloneRequestDto(
                                buyerName = buyerName,
                                serviceDate = "2026-08-18T00:00:00",
                                lines =
                                    listOf(
                                        SalesInvoiceDto.StandaloneLineInputDto(
                                            itemName = "Beratung",
                                            quantity = "1",
                                            grossUnitPrice = gross,
                                            vatRate = rate,
                                        ),
                                    ),
                            ),
                        createdBy = null,
                    ).id
            }
        runBlocking { invoices().issue(id, issuedBy = admin.id) }
        return id
    }

    /**
     * Makes an issued STANDALONE resolvable by writing account numbers straight onto its booking row —
     * the resolver prefers the booking value, so this needs neither a debtor nor a mapping config.
     */
    private fun TestDbScope.makeResolvable(
        invoiceId: Long,
        personenkonto: String = "10001",
        erloeskonto: String = "8400",
    ) {
        val booking = salesInvoices.bookings(invoiceId).first()
        seed.rows.update(
            "sales_invoice_booking",
            mapOf("bp_account_no" to personenkonto, "revenue_account_no" to erloeskonto),
            mapOf("id" to booking.id),
        )
    }

    /** Inserts a raw SalesInvoice row (used to prove POS/DRAFT rows are excluded). */
    private fun TestDbScope.insertRaw(
        origin: RevenueOrigin,
        status: SalesInvoiceStatus,
        number: String?,
    ): Long {
        val now = currentTimeStamp()
        return seed.rows.insert(
            "sales_invoice",
            "shop_id" to seed.firstShop().shopId,
            "revenue_origin" to origin,
            "status" to status,
            "invoice_number" to number,
            "buyer_name" to "Raw $origin $status",
            "issue_date" to now,
            "service_date" to now,
            "created_at" to now,
        )
    }

    private fun zipEntryNames(bytes: ByteArray): List<String> =
        ZipInputStream(bytes.inputStream()).use { zip ->
            generateSequence { zip.nextEntry }.map { it.name }.toList()
        }

    @Test
    fun `export selects STANDALONE and excludes POS and DRAFT`() =
        invoicingTestApp(setupData = { it.seed.shop() }) { _, db ->
            val admin = db.seed.admin(employeeNumber = "AR_A", username = "ar_a")
            val standaloneId = issuedStandalone(admin, "Kanzlei Maas", "119.00")
            db.makeResolvable(standaloneId)
            db.insertRaw(RevenueOrigin.POS_RECEIVABLE, SalesInvoiceStatus.ISSUED, "POS-1")
            db.insertRaw(RevenueOrigin.STANDALONE, SalesInvoiceStatus.DRAFT, null)

            val stats = runBlocking { arExport().statistics(start, end) }
            assertEquals(1, stats.totalInvoices, "only the one issued STANDALONE is selected")
            assertTrue(stats.unresolved.isEmpty(), "the STANDALONE resolves, so preflight is clean")

            val bytes = runBlocking { arExport().export(start, end, exportedBy = admin.id) }
            val names = zipEntryNames(bytes)
            assertTrue(names.contains("document.xml"), "the archive manifest is present, was: $names")
            assertTrue(
                names.any { it.startsWith("Rechnungsdaten_AR_") },
                "a per-invoice AR ledger is present, was: $names",
            )
        }

    @Test
    fun `an unresolvable account blocks the export`() =
        invoicingTestApp(setupData = { it.seed.shop() }) { _, db ->
            val admin = db.seed.admin(employeeNumber = "AR_B", username = "ar_b")
            // Issued STANDALONE with no debtor, no booking accounts, and no Sammeldebitor configured.
            issuedStandalone(admin, "Ohne Konto GmbH", "119.00")

            val stats = runBlocking { arExport().statistics(start, end) }
            assertEquals(1, stats.unresolved.size, "the invoice has no Personenkonto and is flagged")

            val error =
                assertFailsWith<PosException> {
                    runBlocking { arExport().export(start, end, exportedBy = admin.id) }
                }
            assertEquals(PosErrorCode.SALES_INVOICE_EXPORT_BLOCKED, error.code)
        }

    @Test
    fun `a successful export records a DatevExportLog row of type AR_LEDGER`() =
        invoicingTestApp(setupData = { it.seed.shop() }) { _, db ->
            val admin = db.seed.admin(employeeNumber = "AR_C", username = "ar_c")
            val standaloneId = issuedStandalone(admin, "Kanzlei Nord", "238.00")
            db.makeResolvable(standaloneId)

            runBlocking { arExport().export(start, end, exportedBy = admin.id) }

            val count = db.sql.long("SELECT count(*) FROM datev_export_log WHERE export_type = ?", DatevExportType.AR_LEDGER.name)
            assertEquals(1L, count, "the run is recorded as an AR_LEDGER export")
        }

    /**
     * QA finding: the AR export wrote the DATEV-XML Kassen-Name ("Kasse" by default) as `clientName`,
     * while the Kassenbuch and AP exports write the shop's name. All three now share one definition.
     */
    @Test
    fun `document xml names the shop as clientName, like the other DATEV exports`() =
        invoicingTestApp(setupData = { it.seed.shop(shopName = "Testkasse QA") }) { _, db ->
            val admin = db.seed.admin(employeeNumber = "AR_D", username = "ar_d")
            val standaloneId = issuedStandalone(admin, "Kanzlei Ost", "119.00")
            db.makeResolvable(standaloneId)

            val bytes = runBlocking { arExport().export(start, end, exportedBy = admin.id) }
            val documentXml = zipEntryText(bytes, "document.xml")

            assertTrue(documentXml.contains("<clientName>Testkasse QA</clientName>"), documentXml)
        }

    private fun zipEntryText(
        bytes: ByteArray,
        name: String,
    ): String =
        ZipInputStream(bytes.inputStream()).use { zip ->
            generateSequence { zip.nextEntry }.first { it.name == name }
            zip.readBytes().decodeToString()
        }
}
