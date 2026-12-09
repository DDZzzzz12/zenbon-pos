package org.example.project.features.document.data.repository

import kotlinx.datetime.LocalDateTime

/**
 * The parameters of `searchDocuments` and `countDocuments`, built once from a `DocumentSearchFilter` by
 * [DocumentRecordRepositoryImpl] so the page and its total bind the same values. A null value is an off
 * filter; [anyActivity] and [anyStatus] are 1 when their filter is off. [minAmount]/[maxAmount] are the
 * search's one `Double`: filter bounds, never stored or summed.
 */
internal data class SearchBindings(
    val anyActivity: Long,
    val fileType: String?,
    val anyStatus: Long,
    val statuses: List<String>,
    val lowerBound: LocalDateTime?,
    val toDate: LocalDateTime?,
    val monthEnd: LocalDateTime?,
    val uploadedBy: String?,
    val searchPattern: String?,
    val vendorPattern: String?,
    val invoiceNumber: String?,
    val minAmount: Double?,
    val maxAmount: Double?,
    val bankPattern: String?,
    val statementNumber: String?,
)
