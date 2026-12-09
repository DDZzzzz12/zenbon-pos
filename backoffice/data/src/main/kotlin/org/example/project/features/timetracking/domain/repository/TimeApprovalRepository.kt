package org.example.project.features.timetracking.domain.repository

import org.example.project.core.domain.enums.timetracking.ApprovalStatus
import org.example.project.features.timetracking.domain.models.TimeApprovalRecord
import java.util.UUID

interface TimeApprovalRepository {
    fun findById(id: UUID): TimeApprovalRecord?

    fun findByEmployeeAndPeriod(
        employeeId: UUID,
        year: Int,
        month: Int,
    ): TimeApprovalRecord?

    /** The `SUBMITTED` approvals, ordered by `submitted_at, id`. */
    fun findPendingApprovals(): List<TimeApprovalRecord>

    /** Creates a `SUBMITTED` approval stamped now; a second one for the same period is a unique violation. */
    fun create(
        employeeId: UUID,
        year: Int,
        month: Int,
    ): TimeApprovalRecord

    /**
     * Sets [status]. The approver and `approved_at` are recorded only for `APPROVED` with an [approvedBy];
     * a non-null [rejectionReason] is stored, a null one keeps the stored reason.
     */
    fun updateStatus(
        id: UUID,
        status: ApprovalStatus,
        approvedBy: UUID?,
        rejectionReason: String?,
    ): TimeApprovalRecord?
}
