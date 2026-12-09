package org.example.project.features.printer.domain.models

import org.example.project.core.domain.enums.setup.BeepMode
import org.example.project.core.domain.enums.setup.Language

/**
 * The values a create or update writes: the location, its [setup] and the wanted [categoryIds]. Ids that name no
 * product category are dropped silently by the repository.
 */
data class PrinterLocationChange(
    val printerLocation: String,
    val printBill: Boolean,
    val language: Language,
    val beepMode: BeepMode,
    val setup: PrinterSetupChange,
    val categoryIds: List<Long>,
)
