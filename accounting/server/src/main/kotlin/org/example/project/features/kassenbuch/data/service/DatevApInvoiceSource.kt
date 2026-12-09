package org.example.project.features.kassenbuch.data.service

import io.ktor.http.HttpStatusCode
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import org.example.project.core.error.PosErrorCode
import org.example.project.features.document.data.service.InvoiceStornoResolver
import org.example.project.features.document.domain.models.InvoiceRecord
import org.example.project.features.document.domain.repository.DocumentRecordRepository
import org.example.project.features.document.domain.repository.InvoiceRecordRepository
import org.example.project.features.document.domain.service.DocumentKassenbuchLinkResolver
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.infrastructure.errors.PosException

/**
 * The database half of the DATEV AP (Eingangsrechnungen) export.
 *
 * Every method **runs inside the caller's transaction** (`Transactor.run`) and opens none; it returns
 * immutable data ([InvoiceRecord]s, [DatevApSnapshot]), so the caller can read files and build the ZIP after
 * the transaction committed. [kassenbuchLinks] is a fiscal record read of `kassenbuch_header.linked_document_id`;
 * the Kassenbuch exclusion filters its result in Kotlin and becomes a `NOT EXISTS` once `kassenbuch_header` is in
 * one installation schema with the invoices (step 4).
 */
class DatevApInvoiceSource(
    private val invoices: InvoiceRecordRepository,
    private val documents: DocumentRecordRepository,
    private val storno: InvoiceStornoResolver,
    private val shops: ShopInfoRepository,
    private val kassenbuchLinks: DocumentKassenbuchLinkResolver,
) {
    /**
     * The export scope: invoices issued from [startDate] 00:00:00 to [endDate] 23:59:59 (both `YYYY-MM-DD`,
     * both included) whose Beleg is active or that have none, in id order. Either half of a Storno is left
     * out (the pair nets to zero). With [excludeKassenbuchLinked], so is an invoice whose Beleg a Kassenbuch
     * entry references (one batched link read): the cash payment is already in the Kassenbuch export.
     */
    fun invoices(
        startDate: String,
        endDate: String,
        excludeKassenbuchLinked: Boolean,
    ): List<InvoiceRecord> {
        val parsedStart = LocalDate.parse(startDate)
        val parsedEnd = LocalDate.parse(endDate)
        val loaded =
            invoices.issuedBetween(
                LocalDateTime(parsedStart.year, parsedStart.month, parsedStart.day, 0, 0, 0),
                LocalDateTime(parsedEnd.year, parsedEnd.month, parsedEnd.day, 23, 59, 59),
            )
        val frozen = storno.frozenIdsAmong(loaded)
        val live = loaded.filterNot { it.id in frozen }
        if (!excludeKassenbuchLinked) return live

        val linked = kassenbuchLinks.linkedAmong(live.mapNotNull { it.sourceDocumentId }.distinct())
        return live.filter { invoice -> invoice.sourceDocumentId?.let { it !in linked } ?: true }
    }

    /**
     * The default shop's name and the [invoices] in scope with their bookings, VAT breakdowns and Belege (one
     * batched read each). Refuses, in this order, a missing shop 1 (404 "Default shop not found") and an empty
     * scope (404 "No invoices found for the specified date range").
     */
    fun snapshot(
        startDate: String,
        endDate: String,
        excludeKassenbuchLinked: Boolean,
    ): DatevApSnapshot {
        val shop =
            shops.findById(1L)
                ?: throw PosException(PosErrorCode.RESOURCE_NOT_FOUND, HttpStatusCode.NotFound, "Default shop not found")

        val inScope = invoices(startDate, endDate, excludeKassenbuchLinked)
        if (inScope.isEmpty()) {
            throw PosException(
                PosErrorCode.RESOURCE_NOT_FOUND,
                HttpStatusCode.NotFound,
                "No invoices found for the specified date range",
            )
        }

        val ids = inScope.map { it.id }
        val bookings = invoices.bookingsFor(ids)
        val breakdowns = invoices.vatBreakdownFor(ids)
        val belege = documents.findByIds(inScope.mapNotNull { it.sourceDocumentId }.distinct())
        return DatevApSnapshot(
            shopName = shop.shopName,
            invoices =
                inScope.map { invoice ->
                    DatevApInvoice(
                        invoice = invoice,
                        booking = bookings[invoice.id],
                        vatBreakdown = breakdowns[invoice.id].orEmpty(),
                        sourceDocument = invoice.sourceDocumentId?.let { belege[it] },
                    )
                },
        )
    }
}
