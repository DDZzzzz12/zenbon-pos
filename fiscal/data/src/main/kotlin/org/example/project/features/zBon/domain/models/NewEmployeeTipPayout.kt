package org.example.project.features.zBon.domain.models

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.zBon.TipPayoutMethod
import java.math.BigDecimal
import java.util.UUID

/**
 * An `employee_tip_payout` row to insert. [method] is always written (the column default CASH is never relied on);
 * [amount] is stored at the column scale (4); [createdAt] is the caller's clock (`currentTimeStamp()`).
 */
data class NewEmployeeTipPayout(
    val zBonId: Long,
    val employeeId: UUID,
    val kassenbuchHeaderId: Long?,
    val method: TipPayoutMethod,
    val amount: BigDecimal,
    val createdBy: UUID,
    val createdAt: LocalDateTime,
    val reversesPayoutId: Long?,
)
