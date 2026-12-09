package org.example.project.features.zBon.domain.models

import java.math.BigDecimal

/**
 * One `tax_group` row: the VAT totals of closing [zBonId] for one VAT rate ([vatId], the `vat` key). Amounts are at
 * the column scale (4); [vatAmount] is column `tax_amount`.
 */
data class TaxGroupRecord(
    val id: Long,
    val zBonId: Long,
    val vatId: String,
    val netAmount: BigDecimal,
    val vatAmount: BigDecimal,
    val grossAmount: BigDecimal,
)
