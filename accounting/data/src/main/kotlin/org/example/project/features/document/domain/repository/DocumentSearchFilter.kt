package org.example.project.features.document.domain.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.document.ProcessingStatus
import java.math.BigDecimal
import java.util.UUID

/**
 * The filters of [DocumentRecordRepository.search] and [DocumentRecordRepository.count], the fourteen of the
 * deleted frozen `DocumentRepository.search`. Every null filter is off. Blank [searchTerm], [vendorName],
 * [invoiceNumber], [bankName] and [statementNumber] are off too; a blank [fileType] is not. Null or empty
 * [processingStatuses] means every status. [month] is `YYYY-MM` and ignored when unparsable.
 */
data class DocumentSearchFilter(
    val fileType: String? = null,
    val fromDate: LocalDateTime? = null,
    val toDate: LocalDateTime? = null,
    val month: String? = null,
    val uploadedBy: UUID? = null,
    val activeOnly: Boolean = true,
    val searchTerm: String? = null,
    val vendorName: String? = null,
    val invoiceNumber: String? = null,
    val minAmount: BigDecimal? = null,
    val maxAmount: BigDecimal? = null,
    val bankName: String? = null,
    val statementNumber: String? = null,
    val processingStatuses: List<ProcessingStatus>? = null,
)
