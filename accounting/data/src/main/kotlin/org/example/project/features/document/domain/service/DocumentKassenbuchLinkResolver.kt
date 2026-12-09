/**
 * Kassenbuch link lookup for the document feature.
 *
 * @since 2.0.0
 * @author Generated with Claude Code
 */
package org.example.project.features.document.domain.service

import org.example.project.core.domain.dto.document.DocumentDto

/**
 * How the document feature learns about Kassenbuch entries that reference a document.
 *
 * Declared here, implemented by the Kassenbuch feature. The document mapper previously queried
 * `KassenbuchHeaderTable` directly, which made a document-feature file depend on another
 * feature's schema; this interface inverts that dependency.
 *
 * The single abstract member returns the linked entry (the FK is 1:1, so there is at most one);
 * [countLinks] is derived from it so the two can never disagree.
 *
 * The two batch methods, [findLinkedKassenbuchFor] and [linkedAmong], default to the single lookup, so
 * every implementation (test lambdas included) is correct by construction; the Kassenbuch feature
 * overrides them with one query per chunk of ids, which is what keeps a document page's cost fixed.
 *
 * Call every method inside the caller's transaction (`tx.run`): the reads are fiscal record queries of
 * `kassenbuch_header.linked_document_id` and open no transaction of their own.
 */
fun interface DocumentKassenbuchLinkResolver {
    /** The Kassenbuch entry referencing [documentId], or null when none does. */
    fun findLinkedKassenbuch(documentId: Long): DocumentDto.LinkedKassenbuchSummary?

    /** How many Kassenbuch entries reference this document. */
    fun countLinks(documentId: Long): Int = if (findLinkedKassenbuch(documentId) != null) 1 else 0

    /** The Kassenbuch entry referencing each of [documentIds]; an id absent from the map has none. */
    fun findLinkedKassenbuchFor(documentIds: Collection<Long>): Map<Long, DocumentDto.LinkedKassenbuchSummary> =
        documentIds.mapNotNull { id -> findLinkedKassenbuch(id)?.let { id to it } }.toMap()

    /** Those of [documentIds] a Kassenbuch entry references. */
    fun linkedAmong(documentIds: Collection<Long>): Set<Long> = findLinkedKassenbuchFor(documentIds).keys
}
