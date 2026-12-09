package org.example.project.utils

import org.example.project.features.bill.domain.models.BillRecord

/**
 * Whether a Beleg must carry `bill_vat_detail` rows of its own — the one definition the DSFinV-K
 * pre-export check ("N bills are missing VAT breakdown details") counts against.
 *
 * Two kinds of Beleg carry none BY DESIGN, and warning about them told the operator a package
 * that reconciles was incomplete:
 *
 * - a **Forderungsausgleich** (`clearsSalesInvoiceId` set): the VAT was due on the invoice; the export
 *   synthesises one rate-less key-5 Forderungsaufloesung line instead.
 * - a **storno** (`deletedBill` set) whose sale carried none: `deleteBill` copies the negated rows
 *   of the original, so it expects rows iff the original did.
 *
 * Every other Beleg is a sale and must carry rows. A Storno's original is read through `originalOf`.
 */
object BillVatRowExpectation {
    /**
     * A clearing carries none; a sale (no `deleted_bill_id`) carries rows; a Storno expects rows iff the bill it
     * reverses does, followed until a clearing or a sale is reached. [originalOf] names the bill a Storno reverses (its
     * `deleted_bill_id`).
     */
    fun requiresVatRows(
        bill: BillRecord,
        originalOf: (BillRecord) -> BillRecord,
    ): Boolean {
        var current = bill
        while (true) {
            if (current.clearsSalesInvoiceId != null) return false
            if (current.deletedBillId == null) return true
            current = originalOf(current)
        }
    }
}
