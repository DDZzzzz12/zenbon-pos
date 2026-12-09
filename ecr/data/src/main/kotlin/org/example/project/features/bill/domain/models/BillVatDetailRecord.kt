package org.example.project.features.bill.domain.models

import org.example.project.money.Decimal

/**
 * A `bill_vat_detail` row with its VAT entry's rate (joined from `vat`, a fraction at scale 4: 0.1900). The three
 * amounts are at the column scale (4) and gross = net + VAT; a Storno Beleg's rows are the original's, negated.
 */
data class BillVatDetailRecord(
    val id: Long,
    val billId: Long,
    val vatId: String,
    val vatRate: Decimal,
    val vatAmount: Decimal,
    val netAmount: Decimal,
    val totalAmount: Decimal,
)
