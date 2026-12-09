package org.example.project.features.salesinvoice

import app.cash.sqldelight.db.QueryResult
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.document.DocumentType
import org.example.project.db.DatabaseEngine
import org.example.project.features.document.data.repository.DocumentRecordRepositoryImpl
import org.example.project.features.document.domain.repository.DocumentRecordRepository
import org.example.project.features.salesinvoice.data.service.SalesInvoiceArchiver
import org.example.project.features.supplier.AccountingTestRows
import org.example.project.pdf.util.FileStorageHelper
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Behaviour [SalesInvoiceArchiver] must show on every engine: it writes the PDF under the storage root's
 * `OUTGOING_INVOICE` month folder with blocking IO and inserts its `documents` row **in the caller's transaction**,
 * so the row commits or rolls back with the issue that archived it. Subclasses supply a fresh, empty database with the
 * accounting schema through [newEngine].
 */
abstract class SalesInvoiceArchiverContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var documents: DocumentRecordRepository
    private lateinit var archiver: SalesInvoiceArchiver
    private lateinit var root: File
    private val now = LocalDateTime.parse("2026-08-19T10:15:30")
    private val issuer = UUID.randomUUID()
    private val bytes = "%PDF-1.4 archived invoice".toByteArray()

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        root = Files.createTempDirectory("sales-invoice-archiver").toFile()
        documents = DocumentRecordRepositoryImpl(engine) { now }
        archiver = SalesInvoiceArchiver(documents) { now }
        write { AccountingTestRows.employee(engine, issuer) }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
        root.deleteRecursively()
    }

    protected fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun documentCount(): Long =
        write {
            engine.driver
                .executeQuery(
                    null,
                    "SELECT COUNT(*) FROM documents",
                    { cursor ->
                        cursor.next()
                        QueryResult.Value(cursor.getLong(0) ?: 0L)
                    },
                    0,
                ).value
        }

    protected fun archive(content: ByteArray = bytes) =
        archiver.archive(content, identifier = "RE-2026-00042", employeeId = issuer, storageRoot = root.absolutePath)

    @Test
    fun `archives the bytes under the OUTGOING_INVOICE month folder and inserts the row in the caller's transaction`() {
        val stored = write { archive() }

        val monthFolder = File(root, "${FileStorageHelper.getTypeFolder(DocumentType.OUTGOING_INVOICE)}/2026-08")
        val file = File(FileStorageHelper.resolveStoredPath(stored.filePath, root.absolutePath))
        assertTrue(file.exists(), "the PDF is on disk at ${file.path}")
        assertEquals(monthFolder.canonicalPath, file.parentFile.canonicalPath, "the month folder of the issue time")
        assertContentEquals(bytes, file.readBytes())

        val row = assertNotNull(write { documents.findById(stored.id) })
        assertEquals(DocumentType.OUTGOING_INVOICE.name, row.fileType)
        assertEquals(bytes.size.toLong(), row.fileSize)
        assertEquals(sha256(bytes), row.contentHash)
        assertEquals("application/pdf", row.mediaType)
        assertEquals(issuer, row.uploadedBy)
        assertEquals(now, row.uploadedAt)
        assertTrue(row.filename.contains("RE-2026-00042"), row.filename)
    }

    @Test
    fun `the row rolls back with the caller's transaction`() {
        var archivedId: Long? = null
        assertFails {
            write {
                archivedId = archive().id
                throw IllegalStateException("the issue failed after archiving")
            }
        }

        assertNotNull(archivedId, "the archive ran inside the failed transaction")
        assertNull(write { documents.findById(archivedId!!) }, "no documents row survives the rollback")
        assertEquals(0L, documentCount())
    }

    @Test
    fun `a storage failure fails the caller and writes no row`() {
        val blocker = File(root, "not-a-directory").apply { writeText("x") }
        assertFails {
            write { archiver.archive(bytes, identifier = "RE-2026-00043", employeeId = issuer, storageRoot = blocker.absolutePath) }
        }
        assertEquals(0L, documentCount())
    }

    private fun sha256(content: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(content).joinToString("") { "%02x".format(it) }
}
