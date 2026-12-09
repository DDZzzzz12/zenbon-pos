package org.example.project.features.bill.domain.models

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.bill.TipRecipient
import java.math.BigDecimal
import java.util.UUID

/**
 * The criteria of a bill search ([org.example.project.features.bill.domain.repository.BillRepository.search]). A null
 * criterion is not applied. [start] and [end] bound `end_time`, both inclusive; [minAmount] and [maxAmount] bound the
 * paid amount, both inclusive, compared as numbers. [includeDeleted] adds the stornoed originals and the Storno Belege
 * (`deleting_reason` set), [includeTraining] the Schulungsbelege. [offset] rows are skipped and at most [limit]
 * returned; a null [limit] returns every match.
 */
data class BillSearchFilter(
    val employeeId: UUID? = null,
    val tableSessionId: Long? = null,
    val start: LocalDateTime? = null,
    val end: LocalDateTime? = null,
    val minAmount: BigDecimal? = null,
    val maxAmount: BigDecimal? = null,
    val tipRecipient: TipRecipient? = null,
    val includeDeleted: Boolean = false,
    val includeTraining: Boolean = false,
    val offset: Long = 0,
    val limit: Int? = null,
)
