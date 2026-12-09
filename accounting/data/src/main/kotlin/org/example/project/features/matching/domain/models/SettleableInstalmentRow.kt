package org.example.project.features.matching.domain.models

import kotlinx.datetime.LocalDateTime
import java.math.BigDecimal

/**
 * One instalment of an active contract that is still settleable ([openAmount] above zero, or null because nothing
 * has been allocated yet), with the contract fields the contract signals read. [expectedAmount] is the
 * instalment's own, [contractExpectedAmount] the contract's; a reader falls back from the first to the second.
 */
data class SettleableInstalmentRow(
    val instalmentId: Long,
    val contractId: Long,
    val contractName: String,
    val supplierId: Long?,
    val sepaMandateId: String?,
    val expectedAmount: BigDecimal?,
    val contractExpectedAmount: BigDecimal?,
    val tolerancePct: BigDecimal?,
    val toleranceAbs: BigDecimal?,
    val dueDate: LocalDateTime,
    val openAmount: BigDecimal?,
)
