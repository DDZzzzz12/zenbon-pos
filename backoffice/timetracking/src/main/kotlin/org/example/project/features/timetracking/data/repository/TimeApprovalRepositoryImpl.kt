package org.example.project.features.timetracking.data.repository

import org.example.project.backoffice.db.BackofficeDatabases
import org.example.project.backoffice.db.Time_approval
import org.example.project.core.domain.enums.timetracking.ApprovalStatus
import org.example.project.db.DatabaseEngine
import org.example.project.db.adapters.LocalDateTimeTextAdapter
import org.example.project.db.adapters.UuidTextAdapter
import org.example.project.features.timetracking.domain.models.TimeApprovalRecord
import org.example.project.features.timetracking.domain.repository.TimeApprovalRepository
import org.example.project.utils.formatter.currentTimeStamp
import java.util.UUID
import kotlin.uuid.toJavaUuid
import kotlin.uuid.toKotlinUuid

/**
 * [TimeApprovalRepository] on any [DatabaseEngine] (SQLite or PostgreSQL). Never opens a transaction.
 * Writes re-read the row, so a returned record holds exactly what the engine stored.
 */
class TimeApprovalRepositoryImpl(
    engine: DatabaseEngine,
) : TimeApprovalRepository {
    private val queries = BackofficeDatabases.create(engine.driver).timeApprovalQueries

    override fun findById(id: UUID): TimeApprovalRecord? = queries.selectById(id.toKotlinUuid()).executeAsOneOrNull()?.toRecord()

    override fun findByEmployeeAndPeriod(
        employeeId: UUID,
        year: Int,
        month: Int,
    ): TimeApprovalRecord? =
        queries
            .selectByEmployeeAndPeriod(employeeId.toKotlinUuid(), year.toLong(), month.toLong())
            .executeAsOneOrNull()
            ?.toRecord()

    override fun findPendingApprovals(): List<TimeApprovalRecord> = queries.selectByStatus(ApprovalStatus.SUBMITTED.name).executeAsList().map { it.toRecord() }

    override fun create(
        employeeId: UUID,
        year: Int,
        month: Int,
    ): TimeApprovalRecord {
        val id = UUID.randomUUID()
        queries.insert(
            id = id.toKotlinUuid(),
            employeeId = employeeId.toKotlinUuid(),
            periodYear = year.toLong(),
            periodMonth = month.toLong(),
            submittedAt = currentTimeStamp(),
            status = ApprovalStatus.SUBMITTED.name,
        )
        return checkNotNull(findById(id)) { "time approval $id vanished after insert" }
    }

    override fun updateStatus(
        id: UUID,
        status: ApprovalStatus,
        approvedBy: UUID?,
        rejectionReason: String?,
    ): TimeApprovalRecord? {
        val approver = approvedBy?.takeIf { status == ApprovalStatus.APPROVED }
        val changed =
            queries
                .updateStatus(
                    status = status.name,
                    approvedBy = approver?.let { UuidTextAdapter.encode(it.toKotlinUuid()) },
                    approvedAt = approver?.let { LocalDateTimeTextAdapter.encode(currentTimeStamp()) },
                    rejectionReason = rejectionReason,
                    id = id.toKotlinUuid(),
                ).value
        return if (changed > 0L) findById(id) else null
    }

    private fun Time_approval.toRecord() =
        TimeApprovalRecord(
            id = id.toJavaUuid(),
            employeeId = employee_id.toJavaUuid(),
            approvedBy = approved_by?.toJavaUuid(),
            periodYear = period_year.toInt(),
            periodMonth = period_month.toInt(),
            submittedAt = submitted_at,
            approvedAt = approved_at,
            status = ApprovalStatus.valueOf(status),
            rejectionReason = rejection_reason,
        )
}
