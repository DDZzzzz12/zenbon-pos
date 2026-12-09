package org.example.project.features.timetracking.mapper

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.timetracking.TimeEntryDto
import org.example.project.features.timetracking.domain.models.TimeBreakRecord
import org.example.project.features.timetracking.domain.service.TimeValidationService
import org.example.project.utils.formatter.currentTimeStamp

fun TimeEntryView.toResponse(timeValidationService: TimeValidationService? = null): TimeEntryDto.TimeEntryResponseDto {
    val breakList = breaks.map { it.toBreakResponse() }
    val stempledBreak = calculateTotalBreakMinutes(breaks)
    val grossMinutes = calculateGrossMinutes(entry.clockIn, entry.clockOut)
    val effectiveBreak = timeValidationService?.calculateEffectiveBreak(grossMinutes, stempledBreak) ?: stempledBreak
    val netWork = maxOf(0, grossMinutes - effectiveBreak)

    return TimeEntryDto.TimeEntryResponseDto(
        id = entry.id.toString(),
        employeeId = entry.employeeId.toString(),
        employeeName = employeeName,
        employeeNumber = employeeNumber,
        date = entry.date.toString(),
        clockIn = entry.clockIn.toString(),
        clockOut = entry.clockOut?.toString(),
        breaks = breakList,
        totalBreakMinutes = effectiveBreak,
        netWorkMinutes = netWork,
        manualEntry = entry.manualEntry,
        costCenterId = entry.costCenterId?.toString(),
        costCenterCode = costCenterCode,
        costCenterName = costCenterName,
        comment = entry.comment,
        status = entry.status.name,
        createdAt = entry.createdAt.toString(),
        updatedAt = entry.updatedAt.toString(),
    )
}

fun TimeEntryView.toSummary(timeValidationService: TimeValidationService? = null): TimeEntryDto.TimeEntrySummaryDto {
    val stempledBreak = calculateTotalBreakMinutes(breaks)
    val grossMinutes = calculateGrossMinutes(entry.clockIn, entry.clockOut)
    val effectiveBreak = timeValidationService?.calculateEffectiveBreak(grossMinutes, stempledBreak) ?: stempledBreak
    val netWork = maxOf(0, grossMinutes - effectiveBreak)

    return TimeEntryDto.TimeEntrySummaryDto(
        id = entry.id.toString(),
        employeeId = entry.employeeId.toString(),
        employeeName = employeeName,
        date = entry.date.toString(),
        clockIn = entry.clockIn.toString(),
        clockOut = entry.clockOut?.toString(),
        totalBreakMinutes = effectiveBreak,
        netWorkMinutes = netWork,
        costCenterName = costCenterName,
        status = entry.status.name,
        manualEntry = entry.manualEntry,
    )
}

fun TimeEntryView.toActiveShift(): TimeEntryDto.ActiveShiftDto {
    val now = currentTimeStamp()
    val totalBreak = calculateTotalBreakMinutes(breaks)
    val elapsed = minutesBetween(entry.clockIn, now)
    // The open break; with several (not reachable through the service), the latest started.
    val activeBreak = breaks.filter { it.breakEnd == null }.maxByOrNull { it.breakStart }

    return TimeEntryDto.ActiveShiftDto(
        id = entry.id.toString(),
        employeeId = entry.employeeId.toString(),
        employeeName = employeeName,
        employeeNumber = employeeNumber,
        clockIn = entry.clockIn.toString(),
        elapsedMinutes = elapsed,
        isOnBreak = activeBreak != null,
        currentBreakStartedAt = activeBreak?.breakStart?.toString(),
        totalBreakMinutes = totalBreak,
        costCenterName = costCenterName,
    )
}

fun TimeBreakRecord.toBreakResponse(): TimeEntryDto.BreakResponseDto {
    val duration = breakEnd?.let { minutesBetween(breakStart, it) }
    return TimeEntryDto.BreakResponseDto(
        id = id.toString(),
        breakStart = breakStart.toString(),
        breakEnd = breakEnd?.toString(),
        durationMinutes = duration,
    )
}

private fun calculateTotalBreakMinutes(breaks: Iterable<TimeBreakRecord>): Int {
    val now = currentTimeStamp()
    return breaks.sumOf { b ->
        val end = b.breakEnd ?: now
        minutesBetween(b.breakStart, end)
    }
}

private fun calculateGrossMinutes(
    clockIn: LocalDateTime,
    clockOut: LocalDateTime?,
): Int {
    val end = clockOut ?: currentTimeStamp()
    return minutesBetween(clockIn, end)
}

private fun minutesBetween(
    start: LocalDateTime,
    end: LocalDateTime,
): Int {
    val startEpoch = start.toEpochSeconds()
    val endEpoch = end.toEpochSeconds()
    return ((endEpoch - startEpoch) / 60).toInt()
}

private fun LocalDateTime.toEpochSeconds(): Long {
    val date = this.date
    val time = this.time
    val daysSinceEpoch = date.toEpochDays().toLong()
    return daysSinceEpoch * 86400L + time.hour * 3600L + time.minute * 60L + time.second
}
