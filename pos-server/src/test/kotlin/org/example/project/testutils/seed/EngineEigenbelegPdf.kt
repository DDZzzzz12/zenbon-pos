package org.example.project.testutils.seed

import org.example.project.db.DatabaseEngine
import org.example.project.features.document.domain.models.DocumentRecord
import org.example.project.features.document.domain.models.GeneratedPdfFile
import org.example.project.utils.formatter.currentTimeStamp
import java.util.UUID

/**
 * `testutils/FakeEigenbelegPdf` on an engine (step 5, S4b): the two Eigenbeleg halves of a `PdfGenerationService`
 * stand-in, asserting where production calls them through [engine]'s transactor instead of Exposed's transaction
 * manager — [render] with **no** transaction open, [record] inside one. Both throw an [AssertionError], so no catch of
 * an `Exception` along the writer's path can swallow a misplaced call. The file and row it answers are the H2 helper's.
 */
class EngineEigenbelegPdf(
    private val engine: DatabaseEngine,
) {
    /** A generated file named [filename], never written anywhere. */
    fun render(filename: String): GeneratedPdfFile {
        if (engine.transactor.isInTransaction()) throw AssertionError("renderEigenbelegPdf must be called outside any transaction")
        return GeneratedPdfFile(
            filename = filename,
            relativePath = "EIGENBELEGE/fake/$filename",
            fileSize = 1024L,
            contentHash = "fake-hash-$filename",
            generatedAt = currentTimeStamp(),
        )
    }

    /** The row of [file], inserted by [insert] (given the file name) in the caller's transaction. */
    fun record(
        file: GeneratedPdfFile,
        employeeId: UUID,
        insert: (String) -> Long,
    ): DocumentRecord {
        if (!engine.transactor.isInTransaction()) throw AssertionError("recordGeneratedPdf must be called within a transaction")
        return DocumentRecord(
            id = insert(file.filename),
            filename = file.filename,
            fileType = "EIGENBELEG",
            filePath = file.relativePath,
            fileSize = file.fileSize,
            uploadedAt = file.generatedAt,
            updatedAt = null,
            uploadedBy = employeeId,
            metadataJson = null,
            isActive = true,
            contentHash = file.contentHash,
            ocrText = null,
            mediaType = "application/pdf",
            processingStatus = "NONE",
            processingRetryCount = 0,
            processingError = null,
            processingStartedAt = null,
        )
    }
}
