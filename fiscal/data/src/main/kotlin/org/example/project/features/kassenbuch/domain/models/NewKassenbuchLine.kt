package org.example.project.features.kassenbuch.domain.models

import org.example.project.core.domain.enums.kassenbuch.KassenbuchLineKind
import java.math.BigDecimal

/**
 * One line of a [NewKassenbuchEntry], in cash-flow sign. The amounts are written at the column scale (`vorz_betrag`
 * and `skonto` 2, `kostmenge` 4). A [paymentTypeId] no payment type carries is stored NULL: the export then resolves
 * the line to the legacy accounts.
 */
data class NewKassenbuchLine(
    val vorzBetrag: BigDecimal,
    val ustSatz: String?,
    val belegtext: String?,
    val kostmenge: BigDecimal?,
    val skonto: BigDecimal?,
    val kind: KassenbuchLineKind,
    val paymentTypeId: Long?,
)
