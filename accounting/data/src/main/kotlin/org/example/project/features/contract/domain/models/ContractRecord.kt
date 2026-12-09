package org.example.project.features.contract.domain.models

import kotlinx.datetime.LocalDateTime
import java.math.BigDecimal

/**
 * A `contract` row. [interval] is the stored [ContractInterval] name; money is [BigDecimal] at the stored
 * scale (4), because every consumer (alert derivation, tolerance band, instalment status) computes in it.
 */
data class ContractRecord(
    val id: Long,
    val shopId: Long,
    val supplierId: Long?,
    val name: String,
    val description: String?,
    val expectedAmount: BigDecimal?,
    val tolerancePct: BigDecimal?,
    val toleranceAbs: BigDecimal?,
    val interval: String,
    /** 1–31; a value past the end of a short month clamps to the last day. */
    val dueDay: Int,
    /** ISO-8601 weekday, 1 = Monday .. 7 = Sunday; only for WEEKLY. */
    val dueWeekday: Int?,
    val startDate: LocalDateTime,
    val endDate: LocalDateTime?,
    val noticePeriodDays: Int?,
    val expectsInvoice: Boolean,
    val sepaMandateId: String?,
    val defaultAccountNo: String?,
    val defaultBuCode: String?,
    val defaultCostCenter: String?,
    val documentId: Long?,
    val isActive: Boolean,
    val createdAt: LocalDateTime,
    val updatedAt: LocalDateTime?,
)
