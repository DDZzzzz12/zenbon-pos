package org.example.project.features.document.domain.models

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.number
import org.example.project.core.domain.enums.document.DocumentType
import java.util.UUID

/**
 * One `documents` row, every column, as `DocumentRecordRepository` reads it.
 *
 * [processingStatus] is a `ProcessingStatus` constant name (`DocumentRecordRepository.updateProcessingStatus`
 * is its only writer). [processingStartedAt] is epoch milliseconds; it, [processingRetryCount] and
 * [processingError] are read, never written. The helpers derive the folder and size labels the document DTOs
 * carry.
 */
data class DocumentRecord(
    val id: Long,
    val filename: String,
    val fileType: String,
    val filePath: String,
    val fileSize: Long,
    val uploadedAt: LocalDateTime,
    val updatedAt: LocalDateTime?,
    val uploadedBy: UUID,
    val metadataJson: String?,
    val isActive: Boolean,
    val contentHash: String,
    val ocrText: String?,
    val mediaType: String,
    val processingStatus: String,
    val processingRetryCount: Int,
    val processingError: String?,
    val processingStartedAt: Long?,
) {
    /** Checks if this document is a formal invoice. */
    fun isInvoice(): Boolean = fileType == DocumentType.INVOICE.name

    /** Checks if this document is a bank statement. */
    fun isBankStatement(): Boolean = fileType == DocumentType.BANK_STATEMENT.name

    /** The month folder of [uploadedAt], `YYYY-MM` (e.g. "2025-01"). */
    fun getMonthFolder(): String {
        val month =
            uploadedAt.month.number
                .toString()
                .padStart(2, '0')
        return "${uploadedAt.year}-$month"
    }

    /** [fileSize] in human-readable form: "342 B", "45.6 KB", "1.2 MB". */
    fun formatFileSize(): String =
        when {
            fileSize < 1024 -> "$fileSize B"
            fileSize < 1024 * 1024 -> "%.1f KB".format(fileSize / 1024.0)
            else -> "%.1f MB".format(fileSize / (1024.0 * 1024.0))
        }
}
