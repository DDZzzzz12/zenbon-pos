package org.example.project.features.printer.domain.models

import org.example.project.core.domain.enums.setup.BeepMode
import org.example.project.core.domain.enums.setup.Language

/** A `printer_location` row with its [setup] and the product categories routed to it ([categoryIds], ordered by id). */
data class PrinterLocationRecord(
    val id: Long,
    val printerLocation: String,
    val printBill: Boolean,
    val isActive: Boolean,
    val language: Language,
    val beepMode: BeepMode,
    val setup: PrinterSetupRecord,
    val categoryIds: List<Long>,
)
