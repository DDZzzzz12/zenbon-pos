package org.example.project.features.printer.domain.models

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.printer.PrinterDto
import org.example.project.core.domain.enums.setup.PrinterType

/** A `print_job_history` row; [printerLocationName] is the name of its location, if it has one. */
data class PrintJobHistoryRecord(
    val id: Long,
    val printType: PrinterDto.PrintType,
    val printerType: PrinterType,
    val documentId: String,
    val status: PrinterDto.PrintJobStatus,
    val errorMessage: String?,
    val printedAt: LocalDateTime,
    val printedBy: String,
    val printerLocationId: Long?,
    val printerLocationName: String?,
)
