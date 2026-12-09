package org.example.project.features.printer.domain.models

import org.example.project.core.domain.enums.setup.IppDocumentFormat
import org.example.project.core.domain.enums.setup.PrinterType

/** A `printer_setup` row: how to reach one printer. */
data class PrinterSetupRecord(
    val id: Long,
    val printerType: PrinterType,
    val printerName: String?,
    val printerIp: String?,
    val printerPort: Int?,
    val defaultPrinter: Boolean?,
    val ippDocumentFormat: IppDocumentFormat?,
)
