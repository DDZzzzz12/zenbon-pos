package org.example.project.features.timetracking.data.service

import io.ktor.http.HttpStatusCode
import org.example.project.core.domain.dto.timetracking.TimeApprovalDto
import org.example.project.core.domain.enums.timetracking.ApprovalStatus
import org.example.project.core.domain.enums.timetracking.TimeEntryStatus
import org.example.project.core.error.PosErrorCode
import org.example.project.db.Transactor
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.timetracking.domain.models.TimeApprovalRecord
import org.example.project.features.timetracking.domain.models.TimeEntryRecord
import org.example.project.features.timetracking.domain.repository.TimeApprovalRepository
import org.example.project.features.timetracking.domain.repository.TimeBreakRepository
import org.example.project.features.timetracking.domain.repository.TimeEntryRepository
import org.example.project.features.timetracking.domain.service.TimeApprovalService
import org.example.project.features.timetracking.mapper.toPendingApproval
import org.example.project.features.timetracking.mapper.toResponse
import org.example.project.infrastructure.errors.PosException
import org.example.project.utils.formatter.currentTimeStamp
import org.slf4j.LoggerFactory
import java.util.UUID

/**
 * Monthly submission and approval on `Transactor`; no audit row (as before). Employee names are read
 * through [EmployeeRepository] inside the transaction.
 */
class TimeApprovalServiceImpl(
    private val timeApprovalRepository: TimeApprovalRepository,
    private val timeEntryRepository: TimeEntryRepository,
    private val timeBreakRepository: TimeBreakRepository,
    private val employeeRepository: EmployeeRepository,
    private val tx: Transactor,
) : TimeApprovalService {
    private val logger = LoggerFactory.getLogger(TimeApprovalServiceImpl::class.java)

    override suspend fun submitMonth(
        employeeId: String,
        request: TimeApprovalDto.SubmitRequestDto,
    ): TimeApprovalDto.ApprovalResponseDto {
        try {
            request.validate()
        } catch (e: IllegalArgumentException) {
            throw validationFailed(e.message ?: "Invalid request")
        }
        val empId = UUID.fromString(employeeId)

        // Read outside the write transaction, as before (plan decision 7): two racing submits end in the
        // unique violation on (employee_id, period_year, period_month).
        val existing = tx.run { timeApprovalRepository.findByEmployeeAndPeriod(empId, request.year, request.month) }
        if (existing != null) {
            throw PosException(
                PosErrorCode.INVALID_REQUEST,
                HttpStatusCode.Conflict,
                "Month already submitted",
            )
        }

        val entries = tx.run { timeEntryRepository.findByEmployeeAndMonth(empId, request.year, request.month) }
        if (entries.isEmpty()) {
            throw PosException(
                PosErrorCode.RESOURCE_NOT_FOUND,
                HttpStatusCode.NotFound,
                "No time entries found for this period",
            )
        }

        return tx.run(write = true) {
            timeEntryRepository.updateStatusByEmployeeAndMonth(empId, request.year, request.month, TimeEntryStatus.SUBMITTED)
            val approval = timeApprovalRepository.create(empId, request.year, request.month)
            val totalWork = calculateTotalWorkMinutes(entries)
            approval.toNamedResponse(totalWorkMinutes = totalWork)
        }
    }

    override suspend fun approveMonth(
        managerId: String,
        request: TimeApprovalDto.ApproveRequestDto,
    ): TimeApprovalDto.ApprovalResponseDto =
        tx.run(write = true) {
            val approvalId = UUID.fromString(request.approvalId)
            val approval =
                timeApprovalRepository.findById(approvalId)
                    ?: throw PosException(
                        PosErrorCode.RESOURCE_NOT_FOUND,
                        HttpStatusCode.NotFound,
                        "Approval not found",
                    )

            if (approval.status != ApprovalStatus.SUBMITTED) {
                throw PosException(
                    PosErrorCode.INVALID_REQUEST,
                    HttpStatusCode.Conflict,
                    "Can only approve SUBMITTED months",
                )
            }

            timeEntryRepository.updateStatusByEmployeeAndMonth(
                approval.employeeId,
                approval.periodYear,
                approval.periodMonth,
                TimeEntryStatus.APPROVED,
            )

            val updated =
                timeApprovalRepository.updateStatus(
                    approvalId,
                    ApprovalStatus.APPROVED,
                    UUID.fromString(managerId),
                    null,
                ) ?: throw PosException(
                    PosErrorCode.INTERNAL_ERROR,
                    HttpStatusCode.InternalServerError,
                    "Update failed",
                )

            updated.toNamedResponse()
        }

    override suspend fun rejectMonth(
        managerId: String,
        request: TimeApprovalDto.RejectRequestDto,
    ): TimeApprovalDto.ApprovalResponseDto {
        try {
            request.validate()
        } catch (e: IllegalArgumentException) {
            throw validationFailed(e.message ?: "Invalid request")
        }
        return tx.run(write = true) {
            val approvalId = UUID.fromString(request.approvalId)
            val approval =
                timeApprovalRepository.findById(approvalId)
                    ?: throw PosException(
                        PosErrorCode.RESOURCE_NOT_FOUND,
                        HttpStatusCode.NotFound,
                        "Approval not found",
                    )

            if (approval.status != ApprovalStatus.SUBMITTED) {
                throw PosException(
                    PosErrorCode.INVALID_REQUEST,
                    HttpStatusCode.Conflict,
                    "Can only reject SUBMITTED months",
                )
            }

            timeEntryRepository.updateStatusByEmployeeAndMonth(
                approval.employeeId,
                approval.periodYear,
                approval.periodMonth,
                TimeEntryStatus.DRAFT,
            )

            val updated =
                timeApprovalRepository.updateStatus(
                    approvalId,
                    ApprovalStatus.REJECTED,
                    UUID.fromString(managerId),
                    request.reason,
                ) ?: throw PosException(
                    PosErrorCode.INTERNAL_ERROR,
                    HttpStatusCode.InternalServerError,
                    "Update failed",
                )

            updated.toNamedResponse()
        }
    }

    override suspend fun getPendingApprovals(): List<TimeApprovalDto.PendingApprovalDto> =
        tx.run {
            val pending = timeApprovalRepository.findPendingApprovals()
            pending.map { approval ->
                val entries =
                    timeEntryRepository.findByEmployeeAndMonth(
                        approval.employeeId,
                        approval.periodYear,
                        approval.periodMonth,
                    )
                val totalWork = calculateTotalWorkMinutes(entries)
                val employee = employeeOf(approval)
                approval.toPendingApproval(employee.fullName, employee.employeeNumber, totalWork, entries.size)
            }
        }

    override suspend fun getApprovalStatus(
        employeeId: String,
        year: Int,
        month: Int,
    ): TimeApprovalDto.ApprovalResponseDto =
        tx.run {
            val approval =
                timeApprovalRepository.findByEmployeeAndPeriod(UUID.fromString(employeeId), year, month)
                    ?: throw PosException(
                        PosErrorCode.RESOURCE_NOT_FOUND,
                        HttpStatusCode.NotFound,
                        "No approval found for this period",
                    )
            approval.toNamedResponse()
        }

    /** The approval's DTO with the employee's and the approver's names; call inside a transaction. */
    private fun TimeApprovalRecord.toNamedResponse(totalWorkMinutes: Int = 0): TimeApprovalDto.ApprovalResponseDto {
        val employee = employeeOf(this)
        val approverName = approvedBy?.let { employeeRepository.getEmployeeById(it)?.fullName }
        return toResponse(employee.fullName, employee.employeeNumber, approverName, totalWorkMinutes = totalWorkMinutes)
    }

    private fun employeeOf(approval: TimeApprovalRecord) =
        checkNotNull(employeeRepository.getEmployeeById(approval.employeeId)) {
            "time approval ${approval.id} references missing employee ${approval.employeeId}"
        }

    /** Gross minus the stamped breaks (no statutory minimum here, as before); call inside a transaction. */
    private fun calculateTotalWorkMinutes(entries: List<TimeEntryRecord>): Int {
        val breaks = timeBreakRepository.findByEntryIds(entries.map { it.id })
        return entries.sumOf { entry ->
            val clockOut = entry.clockOut ?: currentTimeStamp()
            val grossMinutes = minutesBetween(entry.clockIn, clockOut)
            val breakMinutes =
                breaks[entry.id].orEmpty().sumOf { b ->
                    val bEnd = b.breakEnd ?: currentTimeStamp()
                    minutesBetween(b.breakStart, bEnd)
                }
            grossMinutes - breakMinutes
        }
    }

    private fun minutesBetween(
        start: kotlinx.datetime.LocalDateTime,
        end: kotlinx.datetime.LocalDateTime,
    ): Int {
        val startEpoch = start.date.toEpochDays() * 86400L + start.time.hour * 3600L + start.time.minute * 60L + start.time.second
        val endEpoch = end.date.toEpochDays() * 86400L + end.time.hour * 3600L + end.time.minute * 60L + end.time.second
        return ((endEpoch - startEpoch) / 60).toInt()
    }

    private fun validationFailed(msg: String) =
        PosException(
            PosErrorCode.VALIDATION_FAILED,
            HttpStatusCode.BadRequest,
            msg,
        )
}
