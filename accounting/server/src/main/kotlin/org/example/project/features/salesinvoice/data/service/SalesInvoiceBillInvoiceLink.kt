package org.example.project.features.salesinvoice.data.service

import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.enums.salesinvoice.SalesInvoiceStatus
import org.example.project.features.bill.domain.models.BillRecord
import org.example.project.features.bill.domain.service.BillInvoiceLink
import org.example.project.features.bill.domain.service.LiveBillInvoice
import org.example.project.features.salesinvoice.domain.repository.SalesInvoiceRecordRepository
import org.example.project.features.salesinvoice.domain.service.BillNumberLookup

/**
 * The accounting side of [BillInvoiceLink]: answers the bill's questions from the sales-invoice records. Every
 * method makes repository calls only and opens no transaction, so it answers in the caller's transaction (ecr's
 * bill transactions, fiscal Z-Bon and DSFinV-K reads, a test's `transaction {}`).
 *
 * Koin passes the engine's record repository and ecr's `BillRepository.numbersOf` (`Bill.sq`'s `numbers`), which
 * accounting cannot construct itself: ecr's repository implementation is `:ecr-server`, out of reach.
 */
class SalesInvoiceBillInvoiceLink(
    private val invoices: SalesInvoiceRecordRepository,
    private val billNumbers: BillNumberLookup,
) : BillInvoiceLink {
    override fun liveInvoiceFor(billId: Long): LiveBillInvoice? =
        invoices.liveForBill(billId)?.let { invoice ->
            LiveBillInvoice(
                id = invoice.id,
                invoiceNumber = invoice.invoiceNumber,
                openAmount = invoice.totals.openAmount,
                issued = invoice.status == SalesInvoiceStatus.ISSUED,
            )
        }

    /** A draft's children go with it (ON DELETE CASCADE). Nothing reads the invoice back in the caller's transaction. */
    override fun deleteDraftInvoiceFor(billId: Long) {
        val invoice = invoices.liveForBill(billId) ?: return
        if (invoice.status == SalesInvoiceStatus.DRAFT) invoices.deleteDraft(invoice.id)
    }

    /** The invoices that came from a bill, with that bill's id and number (an invoice whose bill is gone is absent). */
    override fun billLinksForInvoices(invoiceIds: Collection<Long>): Map<Long, BillDto.BillLinkDto> {
        if (invoiceIds.isEmpty()) return emptyMap()
        val billOf = invoices.billLinksFor(invoiceIds).mapNotNull { (invoiceId, billId) -> billId?.let { invoiceId to it } }
        if (billOf.isEmpty()) return emptyMap()
        val numbers = billNumbers.numbersOf(billOf.map { it.second })
        return billOf
            .mapNotNull { (invoiceId, billId) -> numbers[billId]?.let { invoiceId to BillDto.BillLinkDto(billId, it) } }
            .toMap()
    }

    override fun originalBillIdOfClearing(bill: BillRecord): Long? {
        val invoiceId = bill.clearsSalesInvoiceId ?: return null
        val links = invoices.billLinksFor(listOf(invoiceId))
        check(invoiceId in links) { "Bill ${bill.id} clears sales invoice $invoiceId, which does not exist" }
        return links[invoiceId]
    }
}
