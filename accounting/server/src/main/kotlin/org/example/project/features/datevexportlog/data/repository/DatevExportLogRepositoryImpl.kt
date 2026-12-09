package org.example.project.features.datevexportlog.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.accounting.db.AccountingDatabases
import org.example.project.core.domain.enums.setting.DatevExportSource
import org.example.project.db.DatabaseEngine
import org.example.project.features.datevexportlog.domain.models.DatevExportLog
import org.example.project.features.datevexportlog.domain.models.DatevExportType
import org.example.project.features.datevexportlog.domain.repository.DatevExportLogRepository
import java.util.UUID
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.toJavaUuid
import kotlin.uuid.toKotlinUuid

/**
 * [DatevExportLogRepository] on any [DatabaseEngine] (SQLite or PostgreSQL). Never opens a transaction.
 * `exported_at` is stamped from [clock] and the stored row is read back, so the returned record carries
 * the precision the database kept.
 */
@OptIn(ExperimentalUuidApi::class)
class DatevExportLogRepositoryImpl(
    engine: DatabaseEngine,
    private val clock: () -> LocalDateTime,
) : DatevExportLogRepository {
    private val sql = engine.sql
    private val queries = AccountingDatabases.create(engine.driver).datevExportLogQueries

    override fun insert(
        exportType: DatevExportType,
        periodStart: LocalDateTime,
        periodEnd: LocalDateTime,
        exportedByUserId: UUID,
        source: DatevExportSource,
        fileHash: String,
        fileName: String,
        rowCount: Int,
        entryCount: Int,
        periodFolder: String,
    ): DatevExportLog {
        queries.insertLog(
            exportType = exportType.name,
            periodStart = periodStart,
            periodEnd = periodEnd,
            exportedAt = clock(),
            exportedByUserId = exportedByUserId.toKotlinUuid(),
            fileHash = fileHash,
            fileName = fileName,
            rowCount = rowCount.toLong(),
            entryCount = entryCount.toLong(),
            periodFolder = periodFolder,
            source = source.name,
        )
        return checkNotNull(findById(sql.lastInsertId())) { "Inserted DATEV export log not found" }
    }

    override fun findById(id: Long): DatevExportLog? = queries.selectById(id, ::toRecord).executeAsOneOrNull()

    override fun findOverlapping(
        periodStart: LocalDateTime,
        periodEnd: LocalDateTime,
        exportType: DatevExportType?,
        sourceFilter: DatevExportSource?,
    ): List<DatevExportLog> =
        queries
            .selectOverlapping(
                periodEnd = periodEnd,
                periodStart = periodStart,
                exportType = exportType?.name,
                source = sourceFilter?.name,
                mapper = ::toRecord,
            ).executeAsList()

    override fun findLatestEnd(
        type: DatevExportType,
        sourceFilter: DatevExportSource?,
    ): LocalDateTime? = queries.selectLatestEnd(exportType = type.name, source = sourceFilter?.name).executeAsOneOrNull()

    @Suppress("LongParameterList")
    private fun toRecord(
        id: Long,
        exportType: String,
        periodStart: LocalDateTime,
        periodEnd: LocalDateTime,
        exportedAt: LocalDateTime,
        exportedByUserId: kotlin.uuid.Uuid,
        fileHash: String,
        fileName: String,
        rowCount: Long,
        entryCount: Long,
        periodFolder: String,
        source: String,
    ) = DatevExportLog(
        id = id,
        exportType = DatevExportType.valueOf(exportType),
        periodStart = periodStart,
        periodEnd = periodEnd,
        exportedAt = exportedAt,
        exportedByUserId = exportedByUserId.toJavaUuid(),
        fileHash = fileHash,
        fileName = fileName,
        rowCount = rowCount.toInt(),
        entryCount = entryCount.toInt(),
        periodFolder = periodFolder,
        source = DatevExportSource.valueOf(source),
    )
}
