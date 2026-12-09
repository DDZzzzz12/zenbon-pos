package org.example.project.features.timetracking.domain.models

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.timetracking.ApprovalStatus
import java.util.UUID

/** One employee's monthly time submission, as the repository returns it. */
data class TimeApprovalRecord(
    val id: UUID,
    val employeeId: UUID,
    val approvedBy: UUID?,
    val periodYear: Int,
    val periodMonth: Int,
    val submittedAt: LocalDateTime,
    val approvedAt: LocalDateTime?,
    val status: ApprovalStatus,
    val rejectionReason: String?,
)
