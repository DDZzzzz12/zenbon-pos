package org.example.project.features.kassenbuch.domain.models

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import java.math.BigDecimal
import java.util.UUID

/**
 * A `cash_book_close` row: a Kassensturz of a non-fiscal book over [periodStart]..[periodEnd]. The amounts carry the
 * column scale (4); [difference] is `counted − book`, and [differenceHeaderId] is the entry booked for it (null when
 * zero).
 */
data class CashBookCloseRecord(
    val id: Long,
    val cashBookId: Long,
    val periodStart: LocalDate,
    val periodEnd: LocalDate,
    val bookBalance: BigDecimal,
    val countedBalance: BigDecimal,
    val difference: BigDecimal,
    val differenceHeaderId: Long?,
    val closedBy: UUID,
    val closedAt: LocalDateTime,
    val notes: String?,
)
