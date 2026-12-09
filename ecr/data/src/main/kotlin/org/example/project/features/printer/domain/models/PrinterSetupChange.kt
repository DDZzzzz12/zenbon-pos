package org.example.project.features.printer.domain.models

import org.example.project.core.domain.enums.setup.IppDocumentFormat
import org.example.project.core.domain.enums.setup.PrinterType

/** The values a create or update writes to `printer_setup`, whole. */
data class PrinterSetupChange(
    val printerType: PrinterType,
    val printerName: String?,
    val printerIp: String?,
    val printerPort: Int?,
    val defaultPrinter: Boolean?,
    val ippDocumentFormat: IppDocumentFormat?,
)
