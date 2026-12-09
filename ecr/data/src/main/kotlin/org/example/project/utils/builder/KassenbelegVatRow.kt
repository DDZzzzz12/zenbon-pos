package org.example.project.utils.builder

import java.math.BigDecimal

/**
 * One VAT row of a Kassenbeleg: its [rate] (a fraction, `0.19`) picks the Anhang I brutto bucket and its gross
 * [total] is added to it. A Storno Beleg's rows are the original's, negated.
 */
data class KassenbelegVatRow(
    val rate: BigDecimal,
    val total: BigDecimal,
)
