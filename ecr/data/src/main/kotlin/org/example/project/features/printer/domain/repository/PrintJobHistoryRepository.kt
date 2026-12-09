package org.example.project.features.printer.domain.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.features.printer.domain.models.NewPrintJob
import org.example.project.features.printer.domain.models.PrintJobHistoryRecord

/**
 * The print audit trail (`print_job_history`): every print attempt, successful or not. Never opens a transaction;
 * the calling service owns it.
 */
interface PrintJobHistoryRepository {
    /** Records [job] stamped with the repository's clock; returns the new row's id. */
    fun createPrintJob(job: NewPrintJob): Long

    /** Jobs printed in [start]..[end] (both inclusive), newest first (ties by id, descending), at most [limit]. */
    fun listByDateRange(
        start: LocalDateTime,
        end: LocalDateTime,
        limit: Int,
    ): List<PrintJobHistoryRecord>

    /** As [listByDateRange], restricted to the jobs of printer location [locationId]. */
    fun listByLocation(
        locationId: Long,
        start: LocalDateTime,
        end: LocalDateTime,
        limit: Int,
    ): List<PrintJobHistoryRecord>
}
