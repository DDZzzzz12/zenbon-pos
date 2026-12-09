/**
 * Implementation of PrintJobHistoryService for print job history business logic.
 *
 * Throws [org.example.project.infrastructure.errors.PosException] on errors;
 * the global StatusPages handler converts to application/problem+json.
 */
package org.example.project.features.printer.data.service

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.printer.PrinterDto
import org.example.project.db.Transactor
import org.example.project.features.printer.domain.models.PrintJobHistoryRecord
import org.example.project.features.printer.domain.repository.PrintJobHistoryRepository
import org.example.project.features.printer.domain.service.PrintJobHistoryService
import org.slf4j.LoggerFactory

/**
 * Reads the print audit trail in one [Transactor] read. `limit` applies before the in-memory status and type
 * filters, as it always has (a quirk, kept).
 */
class PrintJobHistoryServiceImpl(
    private val printJobHistoryRepository: PrintJobHistoryRepository,
    private val tx: Transactor,
) : PrintJobHistoryService {
    private val logger = LoggerFactory.getLogger(PrintJobHistoryServiceImpl::class.java)

    override suspend fun getPrintJobsByDateRange(
        startDate: LocalDateTime,
        endDate: LocalDateTime,
        limit: Int,
        status: PrinterDto.PrintJobStatus?,
        printType: PrinterDto.PrintType?,
        locationId: Long?,
    ): List<PrinterDto.PrintJobHistoryDto> {
        logger.debug(
            "getPrintJobsByDateRange: startDate={}, endDate={}, limit={}, locationId={}",
            startDate,
            endDate,
            limit,
            locationId,
        )
        val jobs =
            tx.run {
                if (locationId != null) {
                    printJobHistoryRepository.listByLocation(locationId, startDate, endDate, limit)
                } else {
                    printJobHistoryRepository.listByDateRange(startDate, endDate, limit)
                }
            }
        return jobs
            .filter { status == null || it.status == status }
            .filter { printType == null || it.printType == printType }
            .map { it.toDto() }
    }

    private fun PrintJobHistoryRecord.toDto(): PrinterDto.PrintJobHistoryDto =
        PrinterDto.PrintJobHistoryDto(
            id = id,
            printType = printType,
            printerType = printerType,
            documentId = documentId,
            status = status,
            errorMessage = errorMessage,
            printedAt = printedAt,
            printedBy = printedBy,
            printerLocationId = printerLocationId,
            printerLocationName = printerLocationName,
        )
}
