package org.example.project.features.payment.domain.models

import org.example.project.money.Decimal

/**
 * One `vat` row: a VAT rate with its explicit id (`A`, `B`, `C`, ...) and unique class.
 *
 * [vatRate] is a fraction (0.19 = 19 %), read at the column scale (4), so `0.07` reads back as
 * `0.0700`. Compare rates with [Decimal.compareTo] (or [Decimal.equals], which is numeric too), never
 * by their text: `0.19` and `0.1900` are the same rate.
 */
data class VatRecord(
    val id: String,
    val vatClass: String,
    val vatRate: Decimal,
)
