package org.example.project.features.printer.domain.models

import org.example.project.core.domain.dto.printer.PrinterDto
import org.example.project.core.domain.enums.setup.PrinterType

/** One print attempt to record in `print_job_history`; the repository stamps `printed_at`. */
data class NewPrintJob(
    val printType: PrinterDto.PrintType,
    val printerType: PrinterType,
    val documentId: String,
    val status: PrinterDto.PrintJobStatus,
    val errorMessage: String?,
    val printedBy: String,
    val printerLocationId: Long?,
)
