package org.example.project.features.timetracking.mapper

import org.example.project.core.domain.dto.timetracking.TimeApprovalDto
import org.example.project.features.timetracking.domain.models.TimeApprovalRecord

/**
 * [employeeName]/[employeeNumber] are the submitting employee's, [approverName] the approver's (null
 * unless approved); the services read them, the mapper loads nothing.
 */
fun TimeApprovalRecord.toResponse(
    employeeName: String,
    employeeNumber: String,
    approverName: String?,
    totalWorkMinutes: Int = 0,
    totalOvertimeMinutes: Int = 0,
): TimeApprovalDto.ApprovalResponseDto =
    TimeApprovalDto.ApprovalResponseDto(
        id = id.toString(),
        employeeId = employeeId.toString(),
        employeeName = employeeName,
        employeeNumber = employeeNumber.toIntOrNull() ?: 0,
        periodYear = periodYear,
        periodMonth = periodMonth,
        submittedAt = submittedAt.toString(),
        approvedAt = approvedAt?.toString(),
        approvedByName = approverName,
        status = status.name,
        rejectionReason = rejectionReason,
        totalWorkMinutes = totalWorkMinutes,
        totalOvertimeMinutes = totalOvertimeMinutes,
    )

fun TimeApprovalRecord.toPendingApproval(
    employeeName: String,
    employeeNumber: String,
    totalWorkMinutes: Int,
    entryCount: Int,
): TimeApprovalDto.PendingApprovalDto =
    TimeApprovalDto.PendingApprovalDto(
        id = id.toString(),
        employeeId = employeeId.toString(),
        employeeName = employeeName,
        employeeNumber = employeeNumber.toIntOrNull() ?: 0,
        periodYear = periodYear,
        periodMonth = periodMonth,
        submittedAt = submittedAt.toString(),
        totalWorkMinutes = totalWorkMinutes,
        entryCount = entryCount,
    )
