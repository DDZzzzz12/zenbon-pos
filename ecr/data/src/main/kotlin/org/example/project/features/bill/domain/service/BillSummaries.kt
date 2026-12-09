package org.example.project.features.bill.domain.service

import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.table.TableSessionDto
import java.util.UUID

/**
 * The list rows the statistics screens show for bills and table sessions, built by the ecr area
 * so the backoffice reads them without depending on the bill and table-session mappers. Statistics
 * hands over ids only ([summariesOfIds], [sessionSummaryOf]).
 *
 * **Every function runs in the caller's transaction** (it reads the bill and relation rows); it opens
 * none of its own.
 */
interface BillSummaries {
    /** The list rows of the bills [billIds], in that order, batch-loading their relation links once for the whole list. */
    fun summariesOfIds(billIds: List<Long>): List<BillDto.BillSummaryDto>

    /**
     * The summary of the session [sessionId] with its bills, restricted to [employeeId]'s bills when given.
     * [hrNames] names the operator by the personnel last name instead of the username.
     */
    fun sessionSummaryOf(
        sessionId: Long,
        employeeId: UUID?,
        hrNames: Boolean,
    ): TableSessionDto.SessionSummaryDto
}
