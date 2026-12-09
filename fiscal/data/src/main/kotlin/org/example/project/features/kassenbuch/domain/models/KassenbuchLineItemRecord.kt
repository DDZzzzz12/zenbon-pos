package org.example.project.features.kassenbuch.domain.models

import org.example.project.core.domain.enums.kassenbuch.KassenbuchLineKind
import java.math.BigDecimal

/**
 * One `kassenbuch_line_item` row. Decimals carry their column's scale, as the entity read them: [vorzBetrag] and
 * [skonto] scale 2, [kostmenge] and [subBalance] scale 4.
 */
data class KassenbuchLineItemRecord(
    val id: Long,
    val headerId: Long,
    val lineNumber: Int,
    val vorzBetrag: BigDecimal,
    val ustSatz: String?,
    val belegtext: String?,
    val kostmenge: BigDecimal?,
    val skonto: BigDecimal?,
    val subBalance: BigDecimal,
    val kind: KassenbuchLineKind,
    val paymentTypeId: Long?,
)
