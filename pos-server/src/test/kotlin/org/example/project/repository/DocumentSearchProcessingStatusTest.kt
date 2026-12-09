package org.example.project.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.document.ProcessingStatus
import org.example.project.features.document.domain.repository.DocumentRecordRepository
import org.example.project.features.document.domain.repository.DocumentSearchFilter
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.documents.createDocument
import org.example.project.testutils.seed.documents.updateProcessingStatus
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The predicate behind the adminApp work queue.
 *
 * `processing_status` is the document's workflow state, so "show me everything still to be entered"
 * is a status query. The filter is **multi-valued** because the adminApp work queue's buckets are
 * sets: Zu erfassen = NONE/UNPROCESSABLE/FAILED, Zu prüfen = COMPLETED, Fertig = REVIEWED. One
 * request per status was the earlier design and does not survive paging — `offset`/`limit` are
 * per-request, so page 2 of a three-request merge is incoherent by construction.
 *
 * An **empty** list means "no filter", identically to null. That is normalized at the boundary (the
 * route maps a blank parameter to null) and guarded here, so a caller cannot accidentally ask for
 * "match nothing" — a state no screen can escape from.
 *
 * Both `search` and `count` are asserted on every case. They are separate methods that call the
 * same `buildSearchQuery`; if the predicate ever reached only one of them, page 2 of a filtered
 * queue would show rows the total does not account for, and that is what the paired assertion
 * catches.
 *
 * On TestDb since step 5 S4j: documents and status writes through the production `DocumentRecordRepository`.
 */
@Tag("testdb")
@DisplayName("DocumentRecordRepository.search — processingStatus filter")
class DocumentSearchProcessingStatusTest {
    private lateinit var db: TestDbScope
    private lateinit var uploader: UUID
    private val records by lazy { db.seed.repository<DocumentRecordRepository>() }

    private fun scenario(block: () -> Unit) =
        testDbApp(setupData = { it.seed.shop() }) { _, scope ->
            db = scope
            uploader = scope.seed.admin().id
            block()
        }

    /** The record repository's search, first page of 50 (the frozen repository's default page). */
    private fun search(processingStatuses: List<ProcessingStatus>? = null) =
        db.seed.read { records.search(DocumentSearchFilter(processingStatuses = processingStatuses), offset = 0, limit = 50) }

    private fun count(processingStatuses: List<ProcessingStatus>? = null) =
        db.seed.read { records.count(DocumentSearchFilter(processingStatuses = processingStatuses)) }

    @Test
    fun `a status filter returns only the documents at that status`() {
        scenario {
            val ids =
                run {
                    val toCapture = createDocument("zu-erfassen.pdf")
                    val parsed = createDocument("aus-xml.pdf")
                    val done = createDocument("geprueft.pdf")
                    db.seed.updateProcessingStatus(parsed, ProcessingStatus.COMPLETED)
                    db.seed.updateProcessingStatus(done, ProcessingStatus.REVIEWED)
                    Triple(toCapture, parsed, done)
                }
            val (toCapture, parsed, done) = ids

            run {
                assertEquals(
                    listOf(toCapture),
                    search(processingStatuses = listOf(ProcessingStatus.NONE)).map { it.id },
                    "NONE is the column default and must be selectable like any other status",
                )
                assertEquals(1L, count(processingStatuses = listOf(ProcessingStatus.NONE)))

                assertEquals(
                    listOf(parsed),
                    search(processingStatuses = listOf(ProcessingStatus.COMPLETED)).map { it.id },
                )
                assertEquals(1L, count(processingStatuses = listOf(ProcessingStatus.COMPLETED)))

                assertEquals(
                    listOf(done),
                    search(processingStatuses = listOf(ProcessingStatus.REVIEWED)).map { it.id },
                )
                assertEquals(1L, count(processingStatuses = listOf(ProcessingStatus.REVIEWED)))
            }
        }
    }

    @Test
    fun `a null status filter leaves every document in the result`() {
        scenario {
            run {
                createDocument("ohne-status.pdf")
                val reviewed = createDocument("mit-status.pdf")
                db.seed.updateProcessingStatus(reviewed, ProcessingStatus.REVIEWED)
            }

            run {
                // The whole existing search surface has to keep behaving as if the parameter did
                // not exist — every current caller passes nothing.
                val all = search().map { it.id }
                assertEquals(2, all.size, "an absent status filter must not filter anything")
                assertEquals(2L, count())
            }
        }
    }

    @Test
    fun `a status with no documents returns an empty page and a zero total`() {
        scenario {
            createDocument("nur-eines.pdf")

            run {
                // FAILED is never written by this fixture. A status predicate that silently
                // degenerated into "match everything" would return the document here.
                assertTrue(search(processingStatuses = listOf(ProcessingStatus.FAILED)).isEmpty())
                assertEquals(0L, count(processingStatuses = listOf(ProcessingStatus.FAILED)))
            }
        }
    }

    @Test
    fun `a multi-status filter returns the union of those statuses`() {
        scenario {
            val ids =
                run {
                    val toCapture = createDocument("zu-erfassen.pdf")
                    val notConformant = createDocument("minimum-profil.pdf")
                    val broken = createDocument("kaputt.pdf")
                    val parsed = createDocument("aus-xml.pdf")
                    db.seed.updateProcessingStatus(notConformant, ProcessingStatus.UNPROCESSABLE)
                    db.seed.updateProcessingStatus(broken, ProcessingStatus.FAILED)
                    db.seed.updateProcessingStatus(parsed, ProcessingStatus.COMPLETED)
                    listOf(toCapture, notConformant, broken)
                }

            run {
                // The "Zu erfassen" bucket. It has to be ONE query: three separate requests each
                // carry their own offset/limit, so merging them client-side is only coherent on
                // page 1 and cannot produce a usable total or hasMore at all.
                val bucket =
                    search(
                        processingStatuses =
                            listOf(
                                ProcessingStatus.NONE,
                                ProcessingStatus.UNPROCESSABLE,
                                ProcessingStatus.FAILED,
                            ),
                    ).map { it.id }

                assertEquals(ids.sorted(), bucket.sorted())
                assertEquals(
                    3L,
                    count(
                        processingStatuses =
                            listOf(
                                ProcessingStatus.NONE,
                                ProcessingStatus.UNPROCESSABLE,
                                ProcessingStatus.FAILED,
                            ),
                    ),
                    "count must apply the same IN predicate as search, or page 2 disagrees with the total",
                )
            }
        }
    }

    @Test
    fun `an empty status list means no filter, not match-nothing`() {
        scenario {
            run {
                createDocument("eines.pdf")
                val reviewed = createDocument("zwei.pdf")
                db.seed.updateProcessingStatus(reviewed, ProcessingStatus.REVIEWED)
            }

            run {
                // Getting this backwards is easy and the symptom is an empty screen the user cannot
                // escape from: the "Alle" chip clears the bucket, and if that meant "match nothing"
                // the archive would look empty with every filter visibly off.
                assertEquals(2, search(processingStatuses = emptyList()).size)
                assertEquals(2L, count(processingStatuses = emptyList()))
            }
        }
    }

    /** `uploadedBy` has to be a real employee, and `contentHash` is unique, hence the nanoTime suffix. */
    private fun createDocument(filename: String): Long =
        db.seed
            .createDocument(
                filename = filename,
                fileType = "INVOICE",
                filePath = "documents/$filename",
                fileSize = 1_024L,
                uploadedAt = LocalDateTime(2026, 8, 11, 9, 0),
                uploadedBy = uploader,
                contentHash = "hash-" + System.nanoTime(),
                metadataJson = null,
                ocrText = null,
                mediaType = "application/pdf",
            ).id
}
