package org.example.project.features.document

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.document.ProcessingStatus
import org.example.project.core.error.PosErrorCode
import org.example.project.features.document.domain.service.DocumentManagementService
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.documents.createDocument
import org.example.project.testutils.seed.documents.findDocument
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

/**
 * `processing_status` stops being purely "what the parser did" and becomes the document's workflow
 * state. The initial value comes from the parse; [ProcessingStatus.IN_PROGRESS] and
 * [ProcessingStatus.REVIEWED] come from human action.
 *
 * Only those two are settable through the endpoint. The parser's outcomes and the vestigial queue
 * states are not the operator's to write — a client that could set `COMPLETED` would make the
 * column mean two different things at once.
 */
@Tag("testdb")
@DisplayName("DocumentManagementService.updateDocumentStatus")
class DocumentStatusServiceTest {
    private lateinit var repo: TestSeed

    private fun service(): DocumentManagementService = GlobalContext.get().get()

    /** uploadedBy is a real FK: a random UUID fails the write with "Employee not found". */
    private fun uploaderId(): UUID =
        repo
            .employeeByUsername("admin")
            .id

    private fun createDocument(): Long =
        repo
            .createDocument(
                filename = "scan.pdf",
                fileType = "INVOICE",
                filePath = "documents/scan.pdf",
                fileSize = 1_024L,
                uploadedAt = LocalDateTime(2026, 3, 1, 9, 0),
                uploadedBy = uploaderId(),
                contentHash = "hash-${System.nanoTime()}",
                metadataJson = null,
                ocrText = null,
                mediaType = "application/pdf",
            ).id

    @Test
    fun `an operator can move a document to IN_PROGRESS and then REVIEWED`() {
        testDbApp(setupData = { db ->
            repo = db.seed
            db.seed.shop()
            db.seed.admin()
        }) { _, db ->
            val documentId = createDocument()

            runBlocking { service().updateDocumentStatus(documentId, ProcessingStatus.IN_PROGRESS) }
            assertEquals("IN_PROGRESS", assertNotNull(repo.findDocument(documentId)).processingStatus)

            runBlocking { service().updateDocumentStatus(documentId, ProcessingStatus.REVIEWED) }
            assertEquals("REVIEWED", assertNotNull(repo.findDocument(documentId)).processingStatus)
        }
    }

    @Test
    fun `a parser-owned status cannot be set by hand`() {
        testDbApp(setupData = { db ->
            repo = db.seed
            db.seed.shop()
            db.seed.admin()
        }) { _, db ->
            val documentId = createDocument()

            val thrown =
                assertFailsWith<PosException> {
                    runBlocking { service().updateDocumentStatus(documentId, ProcessingStatus.COMPLETED) }
                }
            assertEquals(PosErrorCode.VALIDATION_FAILED, thrown.code)

            assertEquals(
                "NONE",
                assertNotNull(repo.findDocument(documentId)).processingStatus,
                "a rejected status write must change nothing",
            )
        }
    }

    @Test
    fun `an unknown document is a 404, not a silent no-op`() {
        testDbApp(setupData = { db ->
            repo = db.seed
            db.seed.shop()
            db.seed.admin()
        }) { _, db ->
            val thrown =
                assertFailsWith<PosException> {
                    runBlocking { service().updateDocumentStatus(999_999L, ProcessingStatus.REVIEWED) }
                }
            assertEquals(PosErrorCode.RESOURCE_NOT_FOUND, thrown.code)
        }
    }
}
