package org.example.project.features.salesinvoice.data.service

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.number
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.config.getDatevAccountMapping
import org.example.project.core.domain.dto.datev.CellRef
import org.example.project.core.domain.dto.datev.DatevAccountMappingDto
import org.example.project.core.domain.dto.datev.UnassignedSummary
import org.example.project.core.domain.dto.datevxml.DatevArExportDto
import org.example.project.core.domain.enums.setting.DatevExportSource
import org.example.project.core.error.PosErrorCode
import org.example.project.db.Transactor
import org.example.project.export.datevxml.DatevXmlFieldValidator
import org.example.project.export.datevxml.PdfAttachment
import org.example.project.export.datevxml.ar.DatevArExportBuilder
import org.example.project.features.datevexportlog.domain.models.DatevExportType
import org.example.project.features.datevexportlog.domain.service.DatevExportLogService
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceAggregate
import org.example.project.features.salesinvoice.domain.service.SalesInvoiceDatevExportService
import org.example.project.infrastructure.errors.PosException
import org.example.project.pdf.util.FileStorageHelper
import org.example.project.utils.formatter.formatDecimal
import org.slf4j.LoggerFactory
import java.io.File
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.UUID

/**
 * Gathers STANDALONE outgoing invoices for a period, resolves their DATEV accounts per VAT-rate split
 * via [SalesInvoiceDatevAccountResolver], blocks on any unresolvable account (preflight gate), packages
 * the accountsReceivableLedger ZIP through [DatevArExportBuilder], and records the run.
 *
 * Mirrors [org.example.project.features.kassenbuch.data.service.DatevApExportServiceImpl] for the AP
 * side. The deliberate difference is the preflight gate: AP silently *skips* an invoice DATEV would
 * reject, but AR *blocks the whole export* — an omitted outgoing §14 UStG document is a missing entry
 * in the accountant's books, so the operator must fix the account and retry rather than ship a partial.
 *
 * A generation runs in three phases: (1) the configuration reads; (2) **database work** — one read
 * transaction in which [ArExportSource.snapshot] loads the shop name and the in-scope invoices with their
 * aggregates and archived document rows as an immutable [ArExportSnapshot], and commits; (3) **after commit**
 * — the preflight gate, the pure mapping to ledger entries, then the PDF reads and the ZIP build on
 * `Dispatchers.IO`. No file is read and no ZIP is built inside the transaction.
 */
class SalesInvoiceDatevExportServiceImpl(
    private val source: ArExportSource,
    private val configManager: IShopConfigurationManager,
    private val exportLogService: DatevExportLogService,
    private val tx: Transactor,
) : SalesInvoiceDatevExportService {
    private val logger = LoggerFactory.getLogger(SalesInvoiceDatevExportServiceImpl::class.java)

    /** Internal carrier for a completed AR generation step. */
    private data class ArExportData(
        val zipData: ByteArray,
        val invoiceCount: Int,
        val entryCount: Int,
    )

    override suspend fun statistics(
        startDate: String,
        endDate: String,
    ): DatevArExportDto.ArExportStatisticsDto {
        val mapping = configManager.getDatevAccountMapping()
        val sammel = configManager.getDatevArSammeldebitor()
        val invoices = tx.run { source.invoices(startDate, endDate) }.map { it.aggregate }

        val totalAmount =
            invoices.fold(BigDecimal.ZERO) { acc, invoice ->
                acc.add(invoice.header.totals.taxInclusiveTotal ?: BigDecimal.ZERO)
            }

        return DatevArExportDto.ArExportStatisticsDto(
            totalInvoices = invoices.size,
            totalAmount = formatDecimal(totalAmount),
            dateRange = "$startDate – $endDate",
            unresolved = invoices.mapNotNull { unresolvedReason(it, mapping, sammel) },
            unassignedContra = UnassignedSummary.of(invoices.flatMap { unassignedCells(it, mapping) }),
        )
    }

    override suspend fun export(
        startDate: String,
        endDate: String,
        exportedBy: UUID,
    ): ByteArray {
        val data = generate(startDate, endDate)

        val fileName = "datev-ar-${startDate}_$endDate.zip"
        exportLogService.record(
            exportType = DatevExportType.AR_LEDGER,
            periodStart = LocalDateTime(LocalDate.parse(startDate), LocalTime(0, 0)),
            periodEnd = LocalDateTime(LocalDate.parse(endDate), LocalTime(23, 59, 59)),
            exportedByUserId = exportedBy,
            source = DatevExportSource.MANUAL,
            fileBytes = data.zipData,
            fileName = fileName,
            rowCount = data.invoiceCount,
            entryCount = data.entryCount,
            periodFolder = startDate.take(7),
        )
        return data.zipData
    }

    /**
     * Runs the full AR pipeline (config → snapshot → commit → preflight → build) and returns the ZIP bytes plus
     * counts. Throws [PosErrorCode.SALES_INVOICE_EXPORT_BLOCKED] if any invoice's accounts do not resolve.
     */
    private suspend fun generate(
        startDate: String,
        endDate: String,
    ): ArExportData {
        val mapping = configManager.getDatevAccountMapping()
        val sammel = configManager.getDatevArSammeldebitor()
        val consultantNumber = configManager.getDatevXmlConsultantNumber()
        val clientNumber = configManager.getDatevXmlClientNumber()
        val documentStoragePath = configManager.getDocumentStoragePath()

        // Database work: the 404 "Default shop not found" is raised inside.
        val snapshot = tx.run { source.snapshot(startDate, endDate) }
        // The transaction has committed: everything below is pure mapping and file IO.
        val invoices = snapshot.invoices

        val unresolved = invoices.mapNotNull { unresolvedReason(it.aggregate, mapping, sammel) }
        if (unresolved.isNotEmpty()) {
            val numbers = unresolved.joinToString(", ") { it.invoiceNumber }
            throw PosException(
                PosErrorCode.SALES_INVOICE_EXPORT_BLOCKED,
                HttpStatusCode.Conflict,
                "DATEV AR export blocked: ${unresolved.size} invoice(s) have unresolvable accounts: $numbers. " +
                    "Assign a Personenkonto/Sammeldebitor and a revenue account, then retry.",
            )
        }

        val entries = invoices.flatMap { buildArEntries(it.aggregate, mapping, sammel) }
        val config =
            DatevArExportDto.ArExportConfigDto(
                clientName = DatevXmlFieldValidator.clientName(snapshot.shopName, logger),
                consultantNumber = consultantNumber,
                clientNumber = clientNumber,
            )

        // The file reads and the ZIP build block: off the caller's dispatcher (a Netty event loop for a route).
        val (pdfCount, zipData) =
            withContext(Dispatchers.IO) {
                val pdfByInvoiceId = buildInvoiceIdToPdfMap(invoices, documentStoragePath)
                pdfByInvoiceId.size to
                    DatevArExportBuilder.buildExportPackage(
                        entries = entries,
                        config = config,
                        startDate = startDate,
                        endDate = endDate,
                        pdfByInvoiceId = pdfByInvoiceId,
                    )
            }

        logger.info(
            "SalesInvoiceDatevExportServiceImpl.generate: DATEV AR export complete: {} invoices, {} entries, " +
                "{} PDFs, {} bytes",
            invoices.size,
            entries.size,
            pdfCount,
            zipData.size,
        )

        return ArExportData(zipData = zipData, invoiceCount = invoices.size, entryCount = entries.size)
    }

    /**
     * Returns an [DatevArExportDto.UnresolvedInvoiceDto] when the Personenkonto does not resolve or any
     * VAT rate's Erlöskonto does not resolve; else null. Pure over the passed-in config.
     */
    private fun unresolvedReason(
        invoice: SalesInvoiceAggregate,
        mapping: DatevAccountMappingDto.MappingDto?,
        sammel: String?,
    ): DatevArExportDto.UnresolvedInvoiceDto? {
        val booking = invoice.booking
        val header = invoice.header
        val invoiceNumber = header.invoiceNumber ?: "id:${header.id}"

        val personenkonto =
            SalesInvoiceDatevAccountResolver.personenkonto(
                bookingBp = booking?.bpAccountNo,
                debtorNo = invoice.debtor?.debtorNo,
                sammeldebitor = sammel,
            )
        if (personenkonto == null) {
            return DatevArExportDto.UnresolvedInvoiceDto(
                invoiceNumber = invoiceNumber,
                buyerName = header.buyer.name,
                reason = "no Personenkonto and no Sammeldebitor",
            )
        }

        for (row in invoice.vatBreakdown) {
            val rate = row.vatRate.setScale(2, RoundingMode.HALF_UP).toPlainString()
            val erloeskonto =
                SalesInvoiceDatevAccountResolver.erloeskonto(
                    bookingRev = booking?.revenueAccountNo,
                    rate = rate,
                    mapping = mapping,
                )
            // A rate whose revenue cell has „Konto automatisch zuordnen" off is left to DATEV on
            // purpose: exported without accountNo, reported by [unassignedCells], never refused.
            val leftToDatev =
                SalesInvoiceDatevAccountResolver.unassignedCell(booking?.revenueAccountNo, rate, mapping) != null
            if (erloeskonto == null && !leftToDatev) {
                return DatevArExportDto.UnresolvedInvoiceDto(
                    invoiceNumber = invoiceNumber,
                    buyerName = header.buyer.name,
                    reason = "VAT rate $rate unmapped (no revenue account)",
                )
            }
        }
        return null
    }

    /** The switched-off revenue cells [invoice]'s VAT splits book through, one per split. */
    private fun unassignedCells(
        invoice: SalesInvoiceAggregate,
        mapping: DatevAccountMappingDto.MappingDto?,
    ): List<CellRef> {
        val booking = invoice.booking
        return invoice.vatBreakdown.mapNotNull { row ->
            val rate = row.vatRate.setScale(2, RoundingMode.HALF_UP).toPlainString()
            SalesInvoiceDatevAccountResolver.unassignedCell(booking?.revenueAccountNo, rate, mapping)
        }
    }

    /**
     * One [DatevArExportDto.ArLedgerEntryDto] per VAT-rate split, in VAT-row id order (the aggregate's order);
     * caller has verified resolvability.
     */
    private fun buildArEntries(
        invoice: SalesInvoiceAggregate,
        mapping: DatevAccountMappingDto.MappingDto?,
        sammel: String?,
    ): List<DatevArExportDto.ArLedgerEntryDto> {
        val booking = invoice.booking
        val header = invoice.header
        val invoiceNumber = header.invoiceNumber ?: "id:${header.id}"
        val isoDate = header.issueDate.toIsoDate()
        val dueDate = header.dueDate?.toIsoDate()
        val deliveryDate = header.serviceDate.toIsoDate()

        val bpAccountNo =
            SalesInvoiceDatevAccountResolver.personenkonto(
                bookingBp = booking?.bpAccountNo,
                debtorNo = invoice.debtor?.debtorNo,
                sammeldebitor = sammel,
            )

        return invoice.vatBreakdown.map { row ->
            val rate = row.vatRate.setScale(2, RoundingMode.HALF_UP).toPlainString()
            val gross = row.taxableAmount.add(row.vatAmount)
            DatevArExportDto.ArLedgerEntryDto(
                date = isoDate,
                amount = formatDecimal(gross),
                accountNo =
                    SalesInvoiceDatevAccountResolver.erloeskonto(
                        bookingRev = booking?.revenueAccountNo,
                        rate = rate,
                        mapping = mapping,
                    ),
                bpAccountNo = bpAccountNo,
                buCode =
                    SalesInvoiceDatevAccountResolver.buCode(
                        bookingBu = booking?.buCode,
                        rate = rate,
                        vatCategoryCode = row.vatCategoryCode,
                        mapping = mapping,
                    ),
                tax = rate,
                currencyCode = header.currency,
                invoiceId = invoiceNumber,
                bookingText = booking?.bookingText,
                information = header.paymentReference,
                buyerName = header.buyer.name,
                buyerCity = header.buyer.city,
                vatId = header.buyer.vatId,
                dueDate = dueDate,
                deliveryDate = deliveryDate,
            )
        }
    }

    /**
     * Builds the invoiceId→PDF map from each invoice's archived document row, read with the snapshot. A missing
     * row, or a missing or unreadable file, is logged (file) or skipped (row) — a PDF-less ledger still exports,
     * exactly as the AP side does.
     */
    private fun buildInvoiceIdToPdfMap(
        invoices: List<ArExportInvoice>,
        documentStoragePath: String,
    ): Map<String, PdfAttachment> {
        val result = mutableMapOf<String, PdfAttachment>()
        for (invoice in invoices) {
            val header = invoice.aggregate.header
            val invoiceNumber = header.invoiceNumber ?: continue
            val doc = invoice.sourceDocument ?: continue
            val resolvedPath = FileStorageHelper.resolveStoredPath(doc.filePath, documentStoragePath)
            val pdfFile = File(resolvedPath)
            if (!pdfFile.exists() || !pdfFile.isFile) {
                logger.warn(
                    "SalesInvoiceDatevExportServiceImpl.buildInvoiceIdToPdfMap: invoice PDF not found on disk: {} (document {})",
                    doc.filePath,
                    doc.id,
                )
                continue
            }
            try {
                result[invoiceNumber] =
                    PdfAttachment(date = header.issueDate.toIsoDate(), fileName = doc.filename, data = pdfFile.readBytes())
            } catch (e: Exception) {
                logger.warn(
                    "SalesInvoiceDatevExportServiceImpl.buildInvoiceIdToPdfMap: failed to read invoice PDF {}: {}",
                    doc.filePath,
                    e.message,
                )
            }
        }
        return result
    }

    private fun LocalDateTime.toIsoDate(): String = "$year-${month.number.toString().padStart(2, '0')}-${day.toString().padStart(2, '0')}"
}
