package org.example.project.features.contract.domain.models

import kotlinx.datetime.LocalDateTime
import java.math.BigDecimal

/**
 * A `contract_instalment` row. [status] is the stored [ContractInstalmentStatus] name (only `OPEN` or
 * `WAIVED`; `OVERDUE` and `PAID` are derived on read). [openAmount] is written only by the allocation code.
 */
data class ContractInstalmentRecord(
    val id: Long,
    val contractId: Long,
    val dueDate: LocalDateTime,
    val expectedAmount: BigDecimal?,
    val invoiceId: Long?,
    val status: String,
    val openAmount: BigDecimal?,
    val createdAt: LocalDateTime,
)
