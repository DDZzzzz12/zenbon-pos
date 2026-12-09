package org.example.project.features.salesinvoice

import io.ktor.http.HttpStatusCode
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.salesinvoice.RevenueOrigin
import org.example.project.core.domain.enums.salesinvoice.SalesInvoiceStatus
import org.example.project.core.error.PosErrorCode
import org.example.project.features.allocation.data.repository.OverdueCutoff
import org.example.project.features.salesinvoice.domain.models.NewSalesInvoice
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceListFilter
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceParty
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceRecord
import org.example.project.features.salesinvoice.domain.repository.SalesInvoiceRecordRepository
import org.example.project.features.salesinvoice.domain.service.StandaloneInvoiceContent
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.utils.formatter.currentTimeStamp
import java.math.BigDecimal
import java.util.UUID

/**
 * The former bridge helper `RecordBackedSalesInvoices` on a TestDb scope (step 5 S4f; the bridge version was deleted in
 * S4j, its last user moved here): the same calls answered by the production
 * `SalesInvoiceRecordRepository` of [db]'s engine, each one its own transaction, returning the stored record. A write
 * that changes nothing (its compare-and-set lost) is refused with the 409 the service throws for that outcome, as there.
 * Callers re-read with [find] after a write, because records are immutable.
 */
class TestDbSalesInvoices(
    private val db: TestDbScope,
) {
    private val records: SalesInvoiceRecordRepository get() = db.seed.repository()

    fun createDraft(
        shopId: Long,
        revenueOrigin: RevenueOrigin,
        buyerName: String,
        issueDate: LocalDateTime,
        serviceDate: LocalDateTime,
        billId: Long? = null,
    ): SalesInvoiceRecord =
        db.seed.write {
            records.createDraft(
                NewSalesInvoice(
                    shopId = shopId,
                    revenueOrigin = revenueOrigin,
                    buyer = SalesInvoiceParty(name = buyerName.trim()),
                    issueDate = issueDate,
                    serviceDate = serviceDate,
                    billId = billId,
                ),
            )
        }

    fun find(invoice: SalesInvoiceRecord): SalesInvoiceRecord = checkNotNull(db.seed.read { records.findById(invoice.id) }) { "invoice ${invoice.id} vanished" }

    fun replaceDraftContent(
        invoice: SalesInvoiceRecord,
        content: StandaloneInvoiceContent,
    ) {
        if (!db.seed.write { records.replaceDraftContent(invoice.id, content) }) throw immutable(invoice, "edited")
    }

    /** The item names of [invoice]'s lines, in line order (a plain read). */
    fun lineNames(invoice: SalesInvoiceRecord): List<String?> =
        db.sql.strings("SELECT item_name FROM sales_invoice_line WHERE sales_invoice_id = ? ORDER BY line_no, id", invoice.id)

    /** How many VAT breakdown rows [invoice] has (a plain read). */
    fun vatRowCount(invoice: SalesInvoiceRecord): Long = db.sql.long("SELECT count(*) FROM sales_invoice_vat_breakdown WHERE sales_invoice_id = ?", invoice.id)

    fun markIssued(
        invoice: SalesInvoiceRecord,
        invoiceNumber: String,
        issuedBy: UUID?,
    ) {
        if (!db.seed.write { records.markIssued(invoice.id, invoiceNumber, issuedBy) }) throw immutable(invoice, "issued")
    }

    fun markCancelled(
        invoice: SalesInvoiceRecord,
        cancelledBy: UUID?,
        reason: String?,
    ) {
        if (!db.seed.write { records.markCancelled(invoice.id, cancelledBy, reason) }) {
            throw PosException(
                PosErrorCode.SALES_INVOICE_NOT_CANCELLABLE,
                HttpStatusCode.Conflict,
                "Only an ISSUED invoice can be cancelled; invoice ${invoice.id} is ${find(invoice).status}",
            )
        }
    }

    fun deleteDraft(invoice: SalesInvoiceRecord) {
        if (!db.seed.write { records.deleteDraft(invoice.id) }) throw immutable(invoice, "deleted")
    }

    fun updateOpenAmount(
        invoice: SalesInvoiceRecord,
        openAmount: BigDecimal,
    ) {
        db.seed.write { records.setOpenAmount(invoice.id, openAmount) }
    }

    fun hasLiveInvoiceForBill(
        billId: Long,
        excludingInvoiceId: Long? = null,
    ): Boolean = db.seed.read { records.hasLiveInvoiceForBill(billId, excludingInvoiceId) }

    /** The old list signature over the record list: `overdue` implies `open`, overdue = due day before today. */
    fun list(
        status: SalesInvoiceStatus?,
        invoiceTypeCode: String?,
        open: Boolean,
        overdue: Boolean,
        debtorId: Long? = null,
        limit: Int,
        offset: Long,
    ): Pair<List<SalesInvoiceRecord>, Long> {
        val filter =
            SalesInvoiceListFilter(
                status = status?.name,
                invoiceTypeCode = invoiceTypeCode,
                open = open || overdue,
                overdueBefore = if (overdue) OverdueCutoff.of(currentTimeStamp()) else null,
                debtorId = debtorId,
            )
        return db.seed.read { records.list(filter, limit, offset) to records.count(filter) }
    }

    private fun immutable(
        invoice: SalesInvoiceRecord,
        attemptedAction: String,
    ) = PosException(
        PosErrorCode.SALES_INVOICE_IMMUTABLE,
        HttpStatusCode.Conflict,
        "Invoice ${invoice.id} is ${find(invoice).status} and cannot be $attemptedAction. " +
            "An issued invoice changes only through a 381 Gutschrift.",
    )
}
