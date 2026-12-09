package org.example.project.utils

import org.example.project.money.Decimal
import java.math.BigDecimal

/*
 * The edge between the records' [Decimal] and the server's [BigDecimal] arithmetic: both directions go
 * through the plain string, so no digit and no scale is lost. A request `Double` becomes
 * `BigDecimal(rate.toString()).toDecimal()`, which keeps BigDecimal's parsing of `1.0E-4`.
 */

/** This value as a [Decimal], digit for digit and at the same scale. */
fun BigDecimal.toDecimal(): Decimal = Decimal.parse(toPlainString())

/** This value as a [BigDecimal], digit for digit and at the same scale. */
fun Decimal.toBigDecimal(): BigDecimal = BigDecimal(toPlainString())
