/**
 * Repository interface for printer location data access.
 *
 * Returns records; never opens a transaction (the calling service owns it). A missing row is a null or false result.
 */
package org.example.project.features.printer.domain.repository

import org.example.project.features.printer.domain.models.PrinterLocationChange
import org.example.project.features.printer.domain.models.PrinterLocationRecord

interface PrinterLocationRepository {
    /** Inserts the setup, then the location (active), then the links to the existing categories of [change]. */
    fun create(change: PrinterLocationChange): PrinterLocationRecord

    fun findById(id: Long): PrinterLocationRecord?

    /** The location that uses the printer setup [setupId] (the two are 1:1). */
    fun findBySetupId(setupId: Long): PrinterLocationRecord?

    /** All locations ordered by id; inactive ones only with [includeInactive]. */
    fun list(includeInactive: Boolean): List<PrinterLocationRecord>

    /** Writes the setup and the location whole and replaces the category links; null when [id] is unknown. */
    fun update(
        id: Long,
        change: PrinterLocationChange,
    ): PrinterLocationRecord?

    /** False when [id] is unknown. */
    fun setActive(
        id: Long,
        active: Boolean,
    ): Boolean

    fun nameExists(
        name: String,
        excludeId: Long? = null,
    ): Boolean

    /**
     * For each of [categoryIds] that has locations, the locations routed to it (active or not), ordered by id.
     * Categories without a location are absent from the map.
     */
    fun locationsByCategoryIds(categoryIds: Collection<Int>): Map<Int, List<PrinterLocationRecord>>
}
