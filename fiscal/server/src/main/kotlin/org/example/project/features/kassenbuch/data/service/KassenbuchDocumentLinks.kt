package org.example.project.features.kassenbuch.data.service

import org.example.project.features.kassenbuch.domain.repository.KassenbuchRecordRepository
import org.example.project.features.kassenbuch.domain.service.KassenbuchDocuments
import org.slf4j.LoggerFactory

/**
 * The document link of a Kassenbuch entry, on records: link, replace and unlink. Non-suspend; every call runs on the
 * caller's transaction and opens none.
 *
 * The refusals keep the entity repository's types and messages: an [IllegalArgumentException] for a missing entry, an
 * entry already linked, a missing document and a document linked to another entry by [link]; for a missing entry or
 * document by [replace]; and an [IllegalStateException] when [replace]'s document is linked to a different entry.
 * Every guard runs before the one write, so a refusal writes nothing.
 */
class KassenbuchDocumentLinks(
    private val records: KassenbuchRecordRepository,
    private val documents: KassenbuchDocuments,
) {
    private val logger = LoggerFactory.getLogger(KassenbuchDocumentLinks::class.java)

    /** Links document [documentId] to entry [headerId], which must have none; the document must exist and be unlinked. */
    fun link(
        headerId: Long,
        documentId: Long,
    ) {
        val header = records.findHeader(headerId) ?: throw headerNotFound(headerId)
        // 1:1: an entry holds at most one document.
        header.linkedDocumentId?.let { linked ->
            throw IllegalArgumentException("Kassenbuch entry $headerId already has a linked document (id=$linked)")
        }
        if (!documents.documentExists(documentId)) throw documentNotFound(documentId)
        records.headerLinkedTo(documentId)?.let { other ->
            throw IllegalArgumentException(alreadyLinkedTo(documentId, other))
        }
        check(records.setLinkedDocument(headerId, documentId)) { "Kassenbuch header $headerId vanished" }
        logger.info("Linked document $documentId to kassenbuch header $headerId")
    }

    /** Links document [newDocumentId] to entry [headerId] in place of its current one (if any). */
    fun replace(
        headerId: Long,
        newDocumentId: Long,
    ) {
        val header = records.findHeader(headerId) ?: throw headerNotFound(headerId)
        if (!documents.documentExists(newDocumentId)) throw documentNotFound(newDocumentId)
        val linkedTo = records.headerLinkedTo(newDocumentId)
        if (linkedTo != null && linkedTo != headerId) {
            throw IllegalStateException(alreadyLinkedTo(newDocumentId, linkedTo))
        }
        check(records.setLinkedDocument(headerId, newDocumentId)) { "Kassenbuch header $headerId vanished" }
        logger.info("Replaced linked document on kassenbuch header $headerId (old=${header.linkedDocumentId}, new=$newDocumentId)")
    }

    /** Clears the document link of entry [headerId]. */
    fun unlink(headerId: Long) {
        if (!records.clearLinkedDocument(headerId)) throw headerNotFound(headerId)
        logger.info("Unlinked document from kassenbuch header $headerId")
    }

    private fun headerNotFound(headerId: Long) = IllegalArgumentException("Kassenbuch header not found: $headerId")

    private fun documentNotFound(documentId: Long) = IllegalArgumentException("PDF document not found: $documentId")

    companion object {
        /**
         * The refusal text for document [documentId] already linked to entry [headerId]: the guards' message, and the one
         * a caller rebuilds when the unique index on `linked_document_id` refused a link the guard let through.
         */
        fun alreadyLinkedTo(
            documentId: Long,
            headerId: Long,
        ): String = "Document $documentId is already linked to kassenbuch entry $headerId"
    }
}
