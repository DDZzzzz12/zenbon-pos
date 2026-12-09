package org.example.project.features.timetracking.data.repository

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import org.example.project.backoffice.db.BackofficeDatabases
import org.example.project.backoffice.db.Time_entry
import org.example.project.core.domain.enums.timetracking.TimeEntryStatus
import org.example.project.db.DatabaseEngine
import org.example.project.db.adapters.LocalDateTimeTextAdapter
import org.example.project.db.adapters.UuidTextAdapter
import org.example.project.features.timetracking.domain.models.TimeEntryRecord
import org.example.project.features.timetracking.domain.repository.TimeEntryRepository
import org.example.project.utils.formatter.currentTimeStamp
import java.util.UUID
import kotlin.uuid.toJavaUuid
import kotlin.uuid.toKotlinUuid

/**
 * [TimeEntryRepository] on any [DatabaseEngine] (SQLite or PostgreSQL). Never opens a transaction. Writes
 * re-read the row, so a returned record holds exactly what the engine stored.
 */
class TimeEntryRepositoryImpl(
    engine: DatabaseEngine,
) : TimeEntryRepository {
    private val queries = BackofficeDatabases.create(engine.driver).timeEntryQueries

    override fun findById(id: UUID): TimeEntryRecord? = queries.selectById(id.toKotlinUuid()).executeAsOneOrNull()?.toRecord()

    override fun findActiveByEmployeeId(employeeId: UUID): TimeEntryRecord? =
        queries.selectActiveByEmployee(employeeId.toKotlinUuid()).executeAsOneOrNull()?.toRecord()

    override fun findAllActive(): List<TimeEntryRecord> = queries.selectAllActive().executeAsList().map { it.toRecord() }

    override fun findByEmployeeAndMonth(
        employeeId: UUID,
        year: Int,
        month: Int,
    ): List<TimeEntryRecord> {
        val (start, end) = monthRange(year, month)
        return queries.selectByEmployeeAndRange(employeeId.toKotlinUuid(), start, end).executeAsList().map { it.toRecord() }
    }

    override fun findByMonth(
        year: Int,
        month: Int,
    ): List<TimeEntryRecord> {
        val (start, end) = monthRange(year, month)
        return queries.selectByRange(start, end).executeAsList().map { it.toRecord() }
    }

    override fun create(
        employeeId: UUID,
        date: LocalDate,
        clockIn: LocalDateTime,
        manualEntry: Boolean,
        costCenterId: UUID?,
        comment: String?,
        clockOut: LocalDateTime?,
    ): TimeEntryRecord {
        val id = UUID.randomUUID()
        val now = currentTimeStamp()
        queries.insert(
            id = id.toKotlinUuid(),
            employeeId = employeeId.toKotlinUuid(),
            date = date,
            clockIn = clockIn,
            clockOut = clockOut,
            manualEntry = manualEntry,
            costCenterId = costCenterId?.toKotlinUuid(),
            comment = comment,
            status = TimeEntryStatus.DRAFT.name,
            createdAt = now,
            updatedAt = now,
        )
        return checkNotNull(findById(id)) { "time entry $id vanished after insert" }
    }

    override fun updateClockOut(
        id: UUID,
        clockOut: LocalDateTime,
    ): TimeEntryRecord? = rereadIfChanged(id, queries.updateClockOut(clockOut, currentTimeStamp(), id.toKotlinUuid()).value)

    override fun update(
        id: UUID,
        clockIn: LocalDateTime?,
        clockOut: LocalDateTime?,
        costCenterId: UUID?,
        comment: String?,
    ): TimeEntryRecord? {
        val changed =
            queries
                .update(
                    clockIn = clockIn?.let(LocalDateTimeTextAdapter::encode),
                    clockOut = clockOut?.let(LocalDateTimeTextAdapter::encode),
                    costCenterId = costCenterId?.let { UuidTextAdapter.encode(it.toKotlinUuid()) },
                    comment = comment,
                    updatedAt = currentTimeStamp(),
                    id = id.toKotlinUuid(),
                ).value
        return rereadIfChanged(id, changed)
    }

    override fun updateComment(
        id: UUID,
        comment: String,
    ): Boolean = queries.updateComment(comment, currentTimeStamp(), id.toKotlinUuid()).value > 0L

    override fun updateStatus(
        id: UUID,
        status: TimeEntryStatus,
    ): TimeEntryRecord? = rereadIfChanged(id, queries.updateStatus(status.name, currentTimeStamp(), id.toKotlinUuid()).value)

    override fun updateStatusByEmployeeAndMonth(
        employeeId: UUID,
        year: Int,
        month: Int,
        status: TimeEntryStatus,
    ): Int {
        val (start, end) = monthRange(year, month)
        return queries
            .updateStatusByEmployeeAndRange(status.name, currentTimeStamp(), employeeId.toKotlinUuid(), start, end)
            .value
            .toInt()
    }

    override fun delete(id: UUID): Boolean = queries.deleteById(id.toKotlinUuid()).value > 0L

    private fun rereadIfChanged(
        id: UUID,
        changedRows: Long,
    ): TimeEntryRecord? = if (changedRows > 0L) findById(id) else null

    /** The month as the half-open date range `[1st, 1st of the next month)`; December rolls into January. */
    private fun monthRange(
        year: Int,
        month: Int,
    ): Pair<LocalDate, LocalDate> {
        val start = LocalDate(year, month, 1)
        val end = if (month == 12) LocalDate(year + 1, 1, 1) else LocalDate(year, month + 1, 1)
        return start to end
    }

    private fun Time_entry.toRecord() =
        TimeEntryRecord(
            id = id.toJavaUuid(),
            employeeId = employee_id.toJavaUuid(),
            date = date,
            clockIn = clock_in,
            clockOut = clock_out,
            manualEntry = manual_entry,
            costCenterId = cost_center_id?.toJavaUuid(),
            comment = comment,
            status = TimeEntryStatus.valueOf(status),
            createdAt = created_at,
            updatedAt = updated_at,
        )
}
