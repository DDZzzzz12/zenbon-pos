package org.example.project.features.bill.domain.models

import org.example.project.money.Decimal

/** A `bill_vat_detail` row to insert: bill [billId]'s gross [totalAmount] at VAT row [vatId], split into net and VAT. */
data class NewBillVatDetail(
    val billId: Long,
    val vatId: String,
    val vatAmount: Decimal,
    val netAmount: Decimal,
    val totalAmount: Decimal,
)
