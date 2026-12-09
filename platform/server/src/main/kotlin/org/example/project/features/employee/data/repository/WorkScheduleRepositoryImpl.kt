package org.example.project.features.employee.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.features.employee.domain.models.WorkScheduleRecord
import org.example.project.features.employee.domain.repository.WorkScheduleRepository
import org.example.project.platform.db.PlatformDatabases
import org.example.project.utils.formatter.currentTimeStamp
import java.util.UUID
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlin.uuid.toJavaUuid
import kotlin.uuid.toKotlinUuid

/**
 * [WorkScheduleRepository] on any [DatabaseEngine] (SQLite or PostgreSQL). Never opens a transaction: the
 * service owns the boundary.
 */
@OptIn(ExperimentalUuidApi::class)
class WorkScheduleRepositoryImpl(
    engine: DatabaseEngine,
) : WorkScheduleRepository {
    private val queries = PlatformDatabases.create(engine.driver).workScheduleQueries

    override fun findByEmployeeId(employeeId: UUID): List<WorkScheduleRecord> = queries.selectByEmployee(employeeId.toKotlinUuid(), ::toRecord).executeAsList()

    override fun findByEmployeeIdAndDay(
        employeeId: UUID,
        dayOfWeek: Int,
    ): List<WorkScheduleRecord> = queries.selectByEmployeeAndDay(employeeId.toKotlinUuid(), dayOfWeek.toLong(), ::toRecord).executeAsList()

    override fun create(
        employeeId: UUID,
        dayOfWeek: Int,
        startTime: String,
        endTime: String,
        breakDuration: Int,
    ): WorkScheduleRecord {
        val employee = employeeId.toKotlinUuid()
        if (queries.employeeExists(employee).executeAsOne() == 0L) {
            throw NoSuchElementException("Employee not found: $employeeId")
        }
        val now = currentTimeStamp()
        val id = UUID.randomUUID()
        queries.insert(id.toKotlinUuid(), employee, dayOfWeek.toLong(), startTime, endTime, breakDuration.toLong(), now, now)
        return WorkScheduleRecord(id, employeeId, dayOfWeek, startTime, endTime, breakDuration, now, now)
    }

    override fun deleteByEmployeeIdAndDay(
        employeeId: UUID,
        dayOfWeek: Int,
    ) {
        queries.deleteByEmployeeAndDay(employeeId.toKotlinUuid(), dayOfWeek.toLong())
    }

    override fun deleteAllByEmployeeId(employeeId: UUID) {
        queries.deleteAllByEmployee(employeeId.toKotlinUuid())
    }

    @Suppress("LongParameterList")
    private fun toRecord(
        id: Uuid,
        employeeId: Uuid,
        dayOfWeek: Long,
        startTime: String,
        endTime: String,
        breakDuration: Long,
        createdAt: LocalDateTime,
        updatedAt: LocalDateTime,
    ) = WorkScheduleRecord(
        id = id.toJavaUuid(),
        employeeId = employeeId.toJavaUuid(),
        dayOfWeek = dayOfWeek.toInt(),
        startTime = startTime,
        endTime = endTime,
        breakDuration = breakDuration.toInt(),
        createdAt = createdAt,
        updatedAt = updatedAt,
    )
}
