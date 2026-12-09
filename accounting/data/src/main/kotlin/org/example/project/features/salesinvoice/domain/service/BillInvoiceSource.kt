package org.example.project.features.salesinvoice.domain.service

import java.math.BigDecimal

/**
 * The read port onto the till bill an invoice is made from: everything the sales-invoice paths ask about a bill,
 * in the caller's transaction. Its implementation is the only accounting class that reads ecr bill, order-item,
 * VAT, promotion and payment rows (through ecr's record repositories) and the fiscal TSE transaction.
 */
interface BillInvoiceSource {
    /** The bill's facts for the mapper and the invoiceability guard; null when the bill or the shop is missing. */
    fun gather(billId: Long): BillInvoiceFacts?

    /** The sum of the bill's COMPLETED payment legs frozen as receivable; zero for an unknown bill. */
    fun receivableTender(billId: Long): BigDecimal

    /** The bill's number, or null when it does not exist. */
    fun billNumber(billId: Long): String?

    /**
     * The Anhang I payload of the bill's TSE transaction, or null — when the bill is unsigned, was signed in
     * SIMULATION mode, or its transaction is not the one with [expectedTanr] (a snapshot describes one signature).
     */
    fun tseQrPayload(
        billId: Long,
        expectedTanr: Long?,
    ): String?

    fun exists(billId: Long): Boolean
}
