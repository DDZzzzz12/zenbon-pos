package org.example.project.features.bill.mapper

import java.math.BigDecimal

/** One VAT row of a [BillView]: its `vat` entry [vatId] and rate (a fraction, scale 4) and the amounts at scale 4. */
data class BillVatRowView(
    val id: Long,
    val vatId: String,
    val vatRate: BigDecimal,
    val vatAmount: BigDecimal,
    val netAmount: BigDecimal,
    val totalAmount: BigDecimal,
)
