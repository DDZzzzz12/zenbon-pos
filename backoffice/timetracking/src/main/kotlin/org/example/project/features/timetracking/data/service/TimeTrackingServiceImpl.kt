package org.example.project.features.timetracking.data.service

import io.ktor.http.HttpStatusCode
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.timetracking.TimeEntryDto
import org.example.project.core.domain.enums.employee.ContractedHoursPeriod
import org.example.project.core.domain.enums.employee.EmployeeRole
import org.example.project.core.domain.enums.employee.isTerminal
import org.example.project.core.domain.enums.timetracking.TimeEntryStatus
import org.example.project.core.error.PosErrorCode
import org.example.project.core.utils.durationBetween
import org.example.project.db.Transactor
import org.example.project.features.employee.domain.repository.EmployeeInfoRepository
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.timetracking.domain.repository.CostCenterRepository
import org.example.project.features.timetracking.domain.repository.TimeBreakRepository
import org.example.project.features.timetracking.domain.repository.TimeEntryRepository
import org.example.project.features.timetracking.domain.service.TimeTrackingService
import org.example.project.features.timetracking.domain.service.TimeValidationService
import org.example.project.features.timetracking.mapper.toActiveShift
import org.example.project.features.timetracking.mapper.toResponse
import org.example.project.features.timetracking.mapper.toSummary
import org.example.project.infrastructure.errors.PosException
import org.example.project.utils.errorHandling.AuditSpec
import org.example.project.utils.errorHandling.OperationAuditor
import org.example.project.utils.formatter.currentTimeStamp
import org.slf4j.LoggerFactory
import java.math.BigDecimal
import java.util.UUID

/**
 * Time tracking on `Transactor`. The audited operations (clock-in/out, breaks, manual entries, deletion)
 * write their audit row through [OperationAuditor.audited], the body in one write transaction. Employees
 * and cost centers are read through their own repositories inside that transaction.
 */
class TimeTrackingServiceImpl(
    private val timeEntryRepository: TimeEntryRepository,
    private val timeBreakRepository: TimeBreakRepository,
    private val employeeRepository: EmployeeRepository,
    private val employeeInfoRepository: EmployeeInfoRepository,
    costCenterRepository: CostCenterRepository,
    private val timeValidationService: TimeValidationService,
    private val tx: Transactor,
    private val auditor: OperationAuditor,
) : TimeTrackingService {
    private val logger = LoggerFactory.getLogger(TimeTrackingServiceImpl::class.java)
    private val views = TimeEntryViewAssembler(timeBreakRepository, employeeRepository, costCenterRepository)

    override suspend fun clockIn(request: TimeEntryDto.ClockInRequestDto): TimeEntryDto.ActiveShiftDto =
        auditor.audited(
            AuditSpec(
                context = "clockIn(employeeNumber=${request.employeeNumber})",
                employeeId = request.employeeNumber,
                operation = "CLOCK_IN",
                entityType = "TIME_ENTRY",
            ),
        ) {
            tx.run(write = true) {
                val employee =
                    employeeRepository.getEmployeeByEmployeeNumber(request.employeeNumber)
                        ?: throw employeeNotFoundByNumber(request.employeeNumber)

                if (employee.role.isTerminal()) {
                    throw PosException(
                        PosErrorCode.AUTH_FORBIDDEN,
                        HttpStatusCode.Forbidden,
                        "Can not clock in for Terminal account",
                    )
                }

                if (employee.pin != request.pin) {
                    throw invalidCredentials()
                }

                val existing = timeEntryRepository.findActiveByEmployeeId(employee.id)
                if (existing != null) {
                    throw PosException(
                        PosErrorCode.INVALID_REQUEST,
                        HttpStatusCode.Conflict,
                        "Employee already has an active shift",
                    )
                }

                val now = currentTimeStamp()
                val costCenterId =
                    request.costCenterId?.let { UUID.fromString(it) }
                        ?: employee.defaultCostCenterId

                val warnings = timeValidationService.validateRestPeriod(employee.id, now)
                if (warnings.isNotEmpty()) {
                    logger.warn(
                        "TimeTrackingServiceImpl.clockIn: clock-in warnings for employeeNumber={}, warnings={}",
                        employee.employeeNumber,
                        warnings,
                    )
                }

                val entry =
                    timeEntryRepository.create(
                        employeeId = employee.id,
                        date = now.date,
                        clockIn = now,
                        manualEntry = false,
                        costCenterId = costCenterId,
                        comment = request.comment,
                    )

                views.view(entry).toActiveShift()
            }
        }

    override suspend fun clockOut(request: TimeEntryDto.ClockOutRequestDto): TimeEntryDto.TimeEntryResponseDto =
        auditor.audited(
            AuditSpec(
                context = "clockOut(employeeNumber=${request.employeeNumber})",
                employeeId = request.employeeNumber,
                operation = "CLOCK_OUT",
                entityType = "TIME_ENTRY",
            ),
        ) {
            tx.run(write = true) {
                val employee =
                    employeeRepository.getEmployeeByEmployeeNumber(request.employeeNumber)
                        ?: throw employeeNotFoundByNumber(request.employeeNumber)

                if (employee.pin != request.pin) {
                    throw invalidCredentials()
                }

                val activeEntry =
                    timeEntryRepository.findActiveByEmployeeId(employee.id)
                        ?: throw PosException(
                            PosErrorCode.RESOURCE_NOT_FOUND,
                            HttpStatusCode.NotFound,
                            "No active shift found",
                        )

                // End any active break (Review Focus 1: the clock-out closes it, and the response counts it)
                timeBreakRepository.findOpen(activeEntry.id)?.let { timeBreakRepository.end(it.id, currentTimeStamp()) }

                val now = currentTimeStamp()
                request.comment?.let { timeEntryRepository.updateComment(activeEntry.id, it) }
                val updated =
                    timeEntryRepository.updateClockOut(activeEntry.id, now)
                        ?: throw PosException(
                            PosErrorCode.INTERNAL_ERROR,
                            HttpStatusCode.InternalServerError,
                            "Failed to update clock out",
                        )

                views.view(updated).toResponse(timeValidationService)
            }
        }

    override suspend fun startBreak(request: TimeEntryDto.BreakStartRequestDto): TimeEntryDto.ActiveShiftDto =
        auditor.audited(
            AuditSpec(
                context = "startBreak(employeeNumber=${request.employeeNumber})",
                employeeId = request.employeeNumber,
                operation = "START_BREAK",
                entityType = "TIME_ENTRY",
            ),
        ) {
            tx.run(write = true) {
                val employee =
                    employeeRepository.getEmployeeByEmployeeNumber(request.employeeNumber)
                        ?: throw employeeNotFoundByNumber(request.employeeNumber)

                if (employee.pin != request.pin) {
                    throw invalidCredentials()
                }

                val activeEntry =
                    timeEntryRepository.findActiveByEmployeeId(employee.id)
                        ?: throw PosException(
                            PosErrorCode.RESOURCE_NOT_FOUND,
                            HttpStatusCode.NotFound,
                            "No active shift found",
                        )

                val existingBreak = timeBreakRepository.findOpen(activeEntry.id)
                if (existingBreak != null) {
                    throw PosException(
                        PosErrorCode.INVALID_REQUEST,
                        HttpStatusCode.Conflict,
                        "Break already in progress",
                    )
                }

                timeBreakRepository.create(activeEntry.id, currentTimeStamp())

                views.view(activeEntry).toActiveShift()
            }
        }

    override suspend fun endBreak(request: TimeEntryDto.BreakEndRequestDto): TimeEntryDto.ActiveShiftDto =
        auditor.audited(
            AuditSpec(
                context = "endBreak(employeeNumber=${request.employeeNumber})",
                employeeId = request.employeeNumber,
                operation = "END_BREAK",
                entityType = "TIME_ENTRY",
            ),
        ) {
            tx.run(write = true) {
                val employee =
                    employeeRepository.getEmployeeByEmployeeNumber(request.employeeNumber)
                        ?: throw employeeNotFoundByNumber(request.employeeNumber)

                if (employee.pin != request.pin) {
                    throw invalidCredentials()
                }

                val activeEntry =
                    timeEntryRepository.findActiveByEmployeeId(employee.id)
                        ?: throw PosException(
                            PosErrorCode.RESOURCE_NOT_FOUND,
                            HttpStatusCode.NotFound,
                            "No active shift found",
                        )

                val activeBreak =
                    timeBreakRepository.findOpen(activeEntry.id)
                        ?: throw PosException(
                            PosErrorCode.RESOURCE_NOT_FOUND,
                            HttpStatusCode.NotFound,
                            "No active break found",
                        )

                timeBreakRepository.end(activeBreak.id, currentTimeStamp())

                views.view(activeEntry).toActiveShift()
            }
        }

    override suspend fun getActiveShifts(
        employeeId: String,
        seesEveryone: Boolean,
    ): List<TimeEntryDto.ActiveShiftDto> =
        tx.run {
            val employee =
                employeeRepository.getEmployeeById(UUID.fromString(employeeId))
                    ?: throw employeeNotFoundById(employeeId)
            // TIMETRACKING_ALL_READ is what "everyone's entries" means — the capability the
            // shop-wide `/api/timetracking/all` route is gated by. It replaces
            // `role.isManagerOrHigher()`, which decided this from the employee row's role field and
            // therefore gave a purpose-built group whatever its role happened to say.
            //
            // The TERMINAL_DEVICE leg stays and is NOT a capability question: a shared station shows
            // the board of who is currently clocked in, which is the point of an unattended till
            // display. It asks "is this a station", the same distinction the client's nav filter and
            // the server's StationClass draw.
            val entries =
                if (employee.role == EmployeeRole.TERMINAL_DEVICE || seesEveryone) {
                    timeEntryRepository.findAllActive()
                } else {
                    listOfNotNull(timeEntryRepository.findActiveByEmployeeId(employee.id))
                }
            views.views(entries).map { it.toActiveShift() }
        }

    override suspend fun getMyEntries(
        employeeId: String,
        year: Int,
        month: Int,
    ): List<TimeEntryDto.TimeEntrySummaryDto> =
        tx.run {
            val entries = timeEntryRepository.findByEmployeeAndMonth(UUID.fromString(employeeId), year, month)
            views.views(entries).map { it.toSummary(timeValidationService) }
        }

    override suspend fun getMonthlyOverview(
        employeeId: String,
        year: Int,
        month: Int,
    ): TimeEntryDto.MonthlyOverviewDto =
        tx.run {
            val empId = UUID.fromString(employeeId)
            val employee =
                employeeRepository.getEmployeeById(empId)
                    ?: throw employeeNotFoundById(employeeId)

            val entries = timeEntryRepository.findByEmployeeAndMonth(empId, year, month)
            val breaks = timeBreakRepository.findByEntryIds(entries.map { it.id })
            val totalWork =
                entries.sumOf { entry ->
                    val clockOut = entry.clockOut ?: currentTimeStamp()
                    val grossMinutes = minutesBetween(entry.clockIn, clockOut)
                    val stempledBreak =
                        breaks[entry.id].orEmpty().sumOf { b ->
                            val bEnd = b.breakEnd ?: currentTimeStamp()
                            minutesBetween(b.breakStart, bEnd)
                        }
                    val effectiveBreak = timeValidationService.calculateEffectiveBreak(grossMinutes, stempledBreak)
                    grossMinutes - effectiveBreak
                }

            val totalBreaks =
                entries.sumOf { entry ->
                    val clockOut = entry.clockOut ?: currentTimeStamp()
                    val grossMinutes = minutesBetween(entry.clockIn, clockOut)
                    val stempledBreak =
                        breaks[entry.id].orEmpty().sumOf { b ->
                            val bEnd = b.breakEnd ?: currentTimeStamp()
                            minutesBetween(b.breakStart, bEnd)
                        }
                    timeValidationService.calculateEffectiveBreak(grossMinutes, stempledBreak)
                }

            val info = employeeInfoRepository.getEmployeeInfoByEmployeeId(UUID.fromString(employeeId))
            val weeklyHours = info?.contractedWeeklyHours
            val minutesPerHour = BigDecimal(60)
            val targetMonthly =
                info?.contractedHours?.let { contracted ->
                    // The record carries a Decimal; the target is computed in BigDecimal, as before.
                    val hours = BigDecimal(contracted.toPlainString())
                    val monthlyHours =
                        when (info.contractedHoursPeriod) {
                            ContractedHoursPeriod.MONTHLY -> hours
                            else -> hours * BigDecimal(ContractedHoursPeriod.weeksInMonth(year, month))
                        }
                    (monthlyHours * minutesPerHour).toInt()
                }
            val overtime = if (targetMonthly != null) maxOf(0, totalWork - targetMonthly) else 0

            val workingDays = entries.map { it.date }.distinct().size

            val approvalStatus = entries.firstOrNull()?.status?.name ?: TimeEntryStatus.DRAFT.name

            TimeEntryDto.MonthlyOverviewDto(
                employeeId = employeeId,
                employeeName = employee.fullName,
                year = year,
                month = month,
                contractedWeeklyHours = weeklyHours,
                targetMonthlyMinutes = targetMonthly,
                actualWorkMinutes = totalWork,
                overtimeMinutes = overtime,
                totalBreakMinutes = totalBreaks,
                workingDays = workingDays,
                status = approvalStatus,
            )
        }

    override suspend fun createManualEntry(
        request: TimeEntryDto.ManualEntryRequestDto,
        createdByEmployeeId: String,
    ): TimeEntryDto.TimeEntryResponseDto =
        auditor.audited(
            AuditSpec(
                context = "createManualEntry(employeeId=${request.employeeId}, createdBy=$createdByEmployeeId)",
                employeeId = createdByEmployeeId,
                operation = "CREATE_MANUAL_TIME_ENTRY",
                entityType = "TIME_ENTRY",
            ),
        ) {
            try {
                request.validate()
            } catch (e: IllegalArgumentException) {
                throw validationFailed(e.message ?: "Invalid request")
            }
            tx.run(write = true) {
                val date = LocalDate.parse(request.date)
                val startTime = LocalDateTime.parse(request.startTime)
                val endTime = LocalDateTime.parse(request.endTime)
                val costCenterId = request.costCenterId?.let { UUID.fromString(it) }

                val entry =
                    timeEntryRepository.create(
                        employeeId = UUID.fromString(request.employeeId),
                        date = date,
                        clockIn = startTime,
                        manualEntry = true,
                        costCenterId = costCenterId,
                        comment = request.comment,
                        clockOut = endTime,
                    )

                // Create break if specified. Kept for parity (plan decision 7): a break that overflows the
                // start's hour (minute + breakMinutes >= 60) throws from LocalTime.
                if (request.breakMinutes > 0) {
                    val breakEnd =
                        LocalDateTime(
                            startTime.date,
                            kotlinx.datetime.LocalTime(
                                startTime.hour,
                                startTime.minute + request.breakMinutes,
                            ),
                        )
                    timeBreakRepository.create(entry.id, startTime, breakEnd)
                }

                views.view(entry).toResponse(timeValidationService)
            }
        }

    override suspend fun updateEntry(
        entryId: String,
        request: TimeEntryDto.UpdateEntryRequestDto,
    ): TimeEntryDto.TimeEntryResponseDto =
        tx.run(write = true) {
            val id = UUID.fromString(entryId)
            val entry =
                timeEntryRepository.findById(id)
                    ?: throw PosException(
                        PosErrorCode.RESOURCE_NOT_FOUND,
                        HttpStatusCode.NotFound,
                        "Time entry not found",
                    )

            if (entry.status != TimeEntryStatus.DRAFT) {
                throw PosException(
                    PosErrorCode.INVALID_REQUEST,
                    HttpStatusCode.Conflict,
                    "Can only edit DRAFT entries",
                )
            }

            val updated =
                timeEntryRepository.update(
                    id = id,
                    clockIn = request.startTime?.let { LocalDateTime.parse(it) },
                    clockOut = request.endTime?.let { LocalDateTime.parse(it) },
                    costCenterId = request.costCenterId?.let { UUID.fromString(it) },
                    comment = request.comment,
                ) ?: throw PosException(
                    PosErrorCode.INTERNAL_ERROR,
                    HttpStatusCode.InternalServerError,
                    "Update failed",
                )

            views.view(updated).toResponse(timeValidationService)
        }

    override suspend fun deleteEntry(entryId: String) {
        auditor.audited(
            AuditSpec(
                context = "deleteEntry(entryId=$entryId)",
                operation = "DELETE_TIME_ENTRY",
                entityType = "TIME_ENTRY",
            ),
        ) {
            // An entry with breaks is refused by the time_break foreign key, as it always was.
            tx.run(write = true) {
                val id = UUID.fromString(entryId)
                val entry =
                    timeEntryRepository.findById(id)
                        ?: throw PosException(
                            PosErrorCode.RESOURCE_NOT_FOUND,
                            HttpStatusCode.NotFound,
                            "Time entry not found",
                        )

                if (entry.status != TimeEntryStatus.DRAFT) {
                    throw PosException(
                        PosErrorCode.INVALID_REQUEST,
                        HttpStatusCode.Conflict,
                        "Can only delete DRAFT entries",
                    )
                }

                timeEntryRepository.delete(id)
            }
        }
    }

    override suspend fun getTeamEntries(
        year: Int,
        month: Int,
    ): List<TimeEntryDto.TimeEntrySummaryDto> =
        tx.run {
            val entries = timeEntryRepository.findByMonth(year, month)
            views.views(entries).map { it.toSummary(timeValidationService) }
        }

    override suspend fun getAllEntries(
        year: Int,
        month: Int,
    ): List<TimeEntryDto.TimeEntrySummaryDto> = getTeamEntries(year, month)

    override suspend fun getAuthenticatedEntries(request: TimeEntryDto.AuthenticatedEntriesRequestDto): List<TimeEntryDto.TimeEntrySummaryDto> =
        tx.run {
            val employee =
                employeeRepository.getEmployeeByEmployeeNumber(request.employeeNumber)
                    ?: throw employeeNotFoundByNumber(request.employeeNumber)

            if (employee.pin != request.pin) {
                throw invalidCredentials()
            }

            val entries = timeEntryRepository.findByEmployeeAndMonth(employee.id, request.year, request.month)
            views.views(entries).map { it.toSummary(timeValidationService) }
        }

    private fun minutesBetween(
        start: LocalDateTime,
        end: LocalDateTime,
    ): Int = durationBetween(start, end).inWholeMinutes.toInt()

    private fun employeeNotFoundByNumber(num: String) =
        PosException(
            PosErrorCode.EMPLOYEE_NOT_FOUND,
            HttpStatusCode.NotFound,
            "Employee #$num not found",
        )

    private fun employeeNotFoundById(id: String) =
        PosException(
            PosErrorCode.EMPLOYEE_NOT_FOUND,
            HttpStatusCode.NotFound,
            "Employee with id=$id not found",
        )

    private fun invalidCredentials() =
        PosException(
            PosErrorCode.AUTH_INVALID_CREDENTIALS,
            HttpStatusCode.Unauthorized,
            "Invalid credentials",
        )

    private fun validationFailed(msg: String) =
        PosException(
            PosErrorCode.VALIDATION_FAILED,
            HttpStatusCode.BadRequest,
            msg,
        )
}
