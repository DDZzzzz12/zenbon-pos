package org.example.project.features.salesinvoice.data.service

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import org.example.project.core.domain.enums.document.DocumentType
import org.example.project.features.document.data.service.PdfFileStore
import org.example.project.features.document.domain.models.DocumentRecord
import org.example.project.features.document.domain.models.NewDocument
import org.example.project.features.document.domain.repository.DocumentRecordRepository
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/**
 * Archives an issued outgoing invoice's PDF: writes the bytes through [PdfFileStore] (the one storage path,
 * `OUTGOING_INVOICE` month folder, SHA-256 hash) and inserts its `documents` row through [documents] **in the caller's
 * transaction**. Non-suspend and blocking on purpose: the issue and the cancellation call it inside their one write
 * transaction, so the number draw, the invoice's `ISSUED` state and its archived document commit or roll back
 * together — an `ISSUED` §14 invoice without its retained copy (§147 AO) cannot arise.
 *
 * A file already written when the transaction later rolls back stays on disk without a row (an orphan, never served).
 * [clock] is the archive time (filename, month folder, `uploaded_at`); it defaults to the system zone, like
 * `PdfGenerationServiceImpl`.
 */
@OptIn(ExperimentalTime::class)
class SalesInvoiceArchiver(
    private val documents: DocumentRecordRepository,
    private val clock: () -> LocalDateTime = { Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()) },
) {
    fun archive(
        pdfBytes: ByteArray,
        identifier: String,
        employeeId: UUID,
        storageRoot: String,
    ): DocumentRecord {
        val now = clock()
        val type = DocumentType.OUTGOING_INVOICE.name
        val file = PdfFileStore.write(pdfBytes, type, identifier, storageRoot, now)
        return documents.create(
            NewDocument(
                filename = file.filename,
                fileType = type,
                filePath = file.relativePath,
                fileSize = file.size,
                uploadedAt = now,
                uploadedBy = employeeId,
                contentHash = file.contentHash,
                mediaType = "application/pdf",
            ),
        )
    }
}
