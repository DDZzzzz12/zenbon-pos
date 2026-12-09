package org.example.project.features.kassenbuch

import org.example.project.features.document.domain.models.DocumentRecord
import org.example.project.features.document.domain.models.NewDocument
import org.example.project.features.document.domain.repository.DocumentRecordRepository

/**
 * The real repository, except that [create] inserts the same row twice: the second insert hits
 * `documents.file_path`'s unique key, so the generated-PDF insert fails with the driver's own
 * `SQLException` (on PostgreSQL that also aborts the transaction it ran in), as a lock or
 * serialization failure would.
 */
class CollidingDocumentRecordRepository(
    private val real: DocumentRecordRepository,
) : DocumentRecordRepository by real {
    override fun create(document: NewDocument): DocumentRecord {
        real.create(document)
        return real.create(document)
    }
}
