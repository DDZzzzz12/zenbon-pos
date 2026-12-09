package org.example.project.features.timetracking.domain.repository

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.timetracking.TimeEntryStatus
import org.example.project.features.timetracking.domain.models.TimeEntryRecord
import java.util.UUID

/**
 * Time entries. Every write stamps `updated_at`. A month is `[1st, 1st of next month)` by `date`; month
 * lists are ordered by `date, clock_in, id`.
 */
interface TimeEntryRepository {
    fun findById(id: UUID): TimeEntryRecord?

    /** The employee's open entry (no clock-out); with several, the latest clocked in. */
    fun findActiveByEmployeeId(employeeId: UUID): TimeEntryRecord?

    /** Every open entry, ordered by `clock_in, id`. */
    fun findAllActive(): List<TimeEntryRecord>

    fun findByEmployeeAndMonth(
        employeeId: UUID,
        year: Int,
        month: Int,
    ): List<TimeEntryRecord>

    fun findByMonth(
        year: Int,
        month: Int,
    ): List<TimeEntryRecord>

    /** Creates a `DRAFT` entry; [clockOut] is a manual entry's end. */
    fun create(
        employeeId: UUID,
        date: LocalDate,
        clockIn: LocalDateTime,
        manualEntry: Boolean,
        costCenterId: UUID?,
        comment: String?,
        clockOut: LocalDateTime? = null,
    ): TimeEntryRecord

    fun updateClockOut(
        id: UUID,
        clockOut: LocalDateTime,
    ): TimeEntryRecord?

    /** Partial update: a null argument keeps the stored value. */
    fun update(
        id: UUID,
        clockIn: LocalDateTime?,
        clockOut: LocalDateTime?,
        costCenterId: UUID?,
        comment: String?,
    ): TimeEntryRecord?

    /** Sets the comment; false when no entry has [id]. */
    fun updateComment(
        id: UUID,
        comment: String,
    ): Boolean

    fun updateStatus(
        id: UUID,
        status: TimeEntryStatus,
    ): TimeEntryRecord?

    /** Sets the status of every entry of the employee in that month; returns how many rows changed. */
    fun updateStatusByEmployeeAndMonth(
        employeeId: UUID,
        year: Int,
        month: Int,
        status: TimeEntryStatus,
    ): Int

    /**
     * Deletes the entry; false when there is none. An entry that still has breaks is refused by the
     * `time_break` foreign key (no CASCADE), and the database exception propagates, as it always has.
     */
    fun delete(id: UUID): Boolean
}
