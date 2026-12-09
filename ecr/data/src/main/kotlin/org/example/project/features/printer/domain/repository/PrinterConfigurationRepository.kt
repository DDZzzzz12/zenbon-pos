/**
 * Repository interface for printer configuration access.
 *
 * Returns records; never opens a transaction (the calling service owns it).
 */
package org.example.project.features.printer.domain.repository

import org.example.project.features.printer.domain.models.PrinterSetupRecord

interface PrinterConfigurationRepository {
    /** The lowest-id setup marked as default, or null when none is. */
    fun getDefaultPrinter(): PrinterSetupRecord?

    fun getPrinterById(id: Long): PrinterSetupRecord?
}
