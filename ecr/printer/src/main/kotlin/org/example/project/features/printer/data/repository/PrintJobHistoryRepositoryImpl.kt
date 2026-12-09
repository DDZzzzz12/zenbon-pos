@file:OptIn(kotlin.time.ExperimentalTime::class)

package org.example.project.features.printer.data.repository

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import org.example.project.core.domain.dto.printer.PrinterDto
import org.example.project.core.domain.enums.setup.PrinterType
import org.example.project.db.DatabaseEngine
import org.example.project.ecr.db.EcrDatabases
import org.example.project.features.printer.domain.models.NewPrintJob
import org.example.project.features.printer.domain.models.PrintJobHistoryRecord
import org.example.project.features.printer.domain.repository.PrintJobHistoryRepository
import kotlin.time.Clock

/**
 * [PrintJobHistoryRepository] on any [DatabaseEngine] (SQLite or PostgreSQL): one
 * set of queries (the `print_job_history` queries). Never opens a transaction; the calling service owns it.
 *
 * [now] supplies `printed_at`; the default is the host clock in the host's zone, as print jobs have always been
 * stamped (parity; slice-2 follow-up 4).
 */
class PrintJobHistoryRepositoryImpl(
    private val engine: DatabaseEngine,
    private val now: () -> LocalDateTime = ::hostZoneNow,
) : PrintJobHistoryRepository {
    private val queries = EcrDatabases.create(engine.driver).printJobHistoryQueries

    override fun createPrintJob(job: NewPrintJob): Long {
        queries.insertJob(
            print_type = job.printType.name,
            printer_type = job.printerType.name,
            document_id = job.documentId,
            status = job.status.name,
            error_message = job.errorMessage,
            printed_at = now(),
            printed_by = job.printedBy,
            printer_location_id = job.printerLocationId,
        )
        return engine.sql.lastInsertId()
    }

    override fun listByDateRange(
        start: LocalDateTime,
        end: LocalDateTime,
        limit: Int,
    ): List<PrintJobHistoryRecord> = queries.selectJobsByDateRange(start, end, limit.toLong(), ::toRecord).executeAsList()

    override fun listByLocation(
        locationId: Long,
        start: LocalDateTime,
        end: LocalDateTime,
        limit: Int,
    ): List<PrintJobHistoryRecord> = queries.selectJobsByLocation(locationId, start, end, limit.toLong(), ::toRecord).executeAsList()

    @Suppress("LongParameterList") // the column list of a selectJob* row
    private fun toRecord(
        id: Long,
        printType: String,
        printerType: String,
        documentId: String,
        status: String,
        errorMessage: String?,
        printedAt: LocalDateTime,
        printedBy: String,
        printerLocationId: Long?,
        printerLocationName: String?,
    ) = PrintJobHistoryRecord(
        id = id,
        printType = PrinterDto.PrintType.valueOf(printType),
        printerType = PrinterType.valueOf(printerType),
        documentId = documentId,
        status = PrinterDto.PrintJobStatus.valueOf(status),
        errorMessage = errorMessage,
        printedAt = printedAt,
        printedBy = printedBy,
        printerLocationId = printerLocationId,
        printerLocationName = printerLocationName,
    )
}

/** The host clock in the host's zone: `printed_at`'s clock today (parity; slice-2 follow-up 4). */
private fun hostZoneNow(): LocalDateTime = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())
