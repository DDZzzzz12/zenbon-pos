package org.example.project.features.zBon.domain.models

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.zBon.TipPayoutMethod
import java.math.BigDecimal
import java.util.UUID

/**
 * One `employee_tip_payout` row: a cash payout or bank/payroll settlement of a closing's employee tip, or the
 * reversal row of one ([reversesPayoutId] set). [amount] is at the column scale (4). [kassenbuchHeaderId] is the
 * Kassenbuch entry that moved the cash; null for a [TipPayoutMethod.BANK_PAYROLL] settlement and its reversal.
 */
data class EmployeeTipPayoutRecord(
    val id: Long,
    val zBonId: Long,
    val employeeId: UUID,
    val kassenbuchHeaderId: Long?,
    val method: TipPayoutMethod,
    val amount: BigDecimal,
    val createdByEmployeeId: UUID,
    val createdAt: LocalDateTime,
    val reversesPayoutId: Long?,
)
