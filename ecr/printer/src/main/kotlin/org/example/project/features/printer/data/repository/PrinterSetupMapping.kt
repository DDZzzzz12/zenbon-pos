package org.example.project.features.printer.data.repository

import org.example.project.core.domain.enums.setup.IppDocumentFormat
import org.example.project.core.domain.enums.setup.PrinterType
import org.example.project.ecr.db.Printer_setup
import org.example.project.features.printer.domain.models.PrinterSetupRecord

/** Maps a `printer_setup` row to its record (the enums are stored as their names). */
internal fun Printer_setup.toRecord() =
    PrinterSetupRecord(
        id = id,
        printerType = PrinterType.valueOf(printer_type),
        printerName = printer_name,
        printerIp = printer_ip,
        printerPort = printer_port?.toInt(),
        defaultPrinter = default_printer,
        ippDocumentFormat = ippDocumentFormatOf(ipp_document_format),
    )

private fun ippDocumentFormatOf(name: String?): IppDocumentFormat? = name?.let(IppDocumentFormat::valueOf)
