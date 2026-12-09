package org.example.project.features.zBon.domain.models

import java.math.BigDecimal

/** A `tax_group` row to insert for closing [zBonId]; [vatAmount] is written to column `tax_amount`. */
data class NewTaxGroup(
    val zBonId: Long,
    val vatId: String,
    val netAmount: BigDecimal,
    val vatAmount: BigDecimal,
    val grossAmount: BigDecimal,
)
