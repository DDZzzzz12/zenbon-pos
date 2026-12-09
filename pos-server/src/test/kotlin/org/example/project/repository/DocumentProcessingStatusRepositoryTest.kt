package org.example.project.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.document.ProcessingStatus
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.documents.createDocument
import org.example.project.testutils.seed.documents.processingStatus
import org.example.project.testutils.seed.documents.updateProcessingStatus
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.ExperimentalTime

/** On TestDb since step 5 S4j: documents and status writes through the production `DocumentRecordRepository`. */
@OptIn(ExperimentalTime::class)
@Tag("testdb")
@DisplayName("DocumentRecordRepository.updateProcessingStatus")
class DocumentProcessingStatusRepositoryTest {
    private fun scenario(block: TestDbScope.(uploader: UUID) -> Unit) = testDbApp(setupData = { it.seed.shop() }) { _, db -> db.block(db.seed.admin().id) }

    @Test
    fun `a new document starts at NONE and the status can be set`() =
        scenario { uploader ->
            val documentId = createDocument(uploader)

            // The column default, before anything writes to it.
            assertEquals("NONE", processingStatus(documentId))

            seed.updateProcessingStatus(documentId, ProcessingStatus.COMPLETED)

            // Read back in its own connection, after the writing transaction committed.
            assertEquals("COMPLETED", processingStatus(documentId))
        }

    @Test
    fun `the stored value is always an exact enum constant name`() =
        scenario { uploader ->
            val documentId = createDocument(uploader)

            // DocumentMapper reads this column with a bare ProcessingStatus.valueOf() and no
            // fallback, so any value that is not an exact constant name makes every later read
            // of the document throw. Pin every constant, not just the ones this feature writes.
            for (status in ProcessingStatus.entries) {
                seed.updateProcessingStatus(documentId, status)
                val stored = processingStatus(documentId)!!
                assertEquals(status.name, stored)
                assertEquals(status, ProcessingStatus.valueOf(stored))
            }
        }

    @Test
    fun `an unknown document id returns false rather than throwing`() =
        scenario { _ ->
            // The upload path calls this after the document transaction has already committed and
            // must never fail the upload, so a missing row is a false, not an exception.
            assertFalse(seed.updateProcessingStatus(999_999L, ProcessingStatus.FAILED))
        }

    /** `uploadedBy` has to be a real employee — `create` rejects an unknown UUID. */
    private fun TestDbScope.createDocument(uploader: UUID): Long {
        // uploadDocument rejects duplicate hashes, so keep each created document distinct.
        val contentHash = "hash-" + System.nanoTime()
        return seed
            .createDocument(
                filename = "scan.pdf",
                fileType = "INVOICE",
                filePath = "documents/scan.pdf",
                fileSize = 1_024L,
                uploadedAt = LocalDateTime(2026, 8, 10, 9, 0),
                uploadedBy = uploader,
                contentHash = contentHash,
                metadataJson = null,
                ocrText = null,
                mediaType = "application/pdf",
            ).id
    }
}
