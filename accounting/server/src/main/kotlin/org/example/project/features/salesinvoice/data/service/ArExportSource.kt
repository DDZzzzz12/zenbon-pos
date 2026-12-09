package org.example.project.features.salesinvoice.data.service

import io.ktor.http.HttpStatusCode
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import org.example.project.core.error.PosErrorCode
import org.example.project.features.document.domain.repository.DocumentRecordRepository
import org.example.project.features.salesinvoice.domain.repository.SalesInvoiceRecordRepository
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.infrastructure.errors.PosException

/**
 * The database half of the DATEV AR (Debitoren) export.
 *
 * Every method **runs inside the caller's transaction** (`Transactor.run`) and opens none; it returns immutable
 * records ([ArExportInvoice], [ArExportSnapshot]), so the caller can read the PDFs and build the ZIP after the
 * transaction committed.
 */
class ArExportSource(
    private val salesInvoices: SalesInvoiceRecordRepository,
    private val documents: DocumentRecordRepository,
    private val shops: ShopInfoRepository,
) {
    /**
     * The export scope: `STANDALONE` invoices, `ISSUED` or `CANCELLED`, issued from [startDate] 00:00:00 to
     * [endDate] 23:59:59 (both `YYYY-MM-DD`, both included), in `invoice_number` order, each with its aggregate
     * and archived document row (one batched document read).
     */
    fun invoices(
        startDate: String,
        endDate: String,
    ): List<ArExportInvoice> {
        val headers =
            salesInvoices.standaloneBookedBetween(
                LocalDateTime(LocalDate.parse(startDate), LocalTime(0, 0)),
                LocalDateTime(LocalDate.parse(endDate), LocalTime(23, 59, 59)),
            )
        val archives = documents.findByIds(headers.mapNotNull { it.documentId }.distinct())
        return headers.map { header ->
            ArExportInvoice(
                aggregate = checkNotNull(salesInvoices.loadAggregate(header.id)) { "Sales invoice ${header.id} vanished mid-read" },
                sourceDocument = header.documentId?.let { archives[it] },
            )
        }
    }

    /** The default shop's name and [invoices]. Refuses a missing shop 1 (404 "Default shop not found"). */
    fun snapshot(
        startDate: String,
        endDate: String,
    ): ArExportSnapshot {
        val shop =
            shops.findById(1L)
                ?: throw PosException(PosErrorCode.RESOURCE_NOT_FOUND, HttpStatusCode.NotFound, "Default shop not found")
        return ArExportSnapshot(shopName = shop.shopName, invoices = invoices(startDate, endDate))
    }
}
