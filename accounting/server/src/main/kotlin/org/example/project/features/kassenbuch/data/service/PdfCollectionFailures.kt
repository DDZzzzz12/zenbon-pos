package org.example.project.features.kassenbuch.data.service

import java.sql.SQLException

/**
 * Which failure while collecting a DATEV Kassenbuch export's PDFs fails the whole export.
 *
 * The PDFs are collected after the export's snapshot transaction. A missing or unreadable file and a failing Z-Bon
 * render are skipped with a warning, as they always were. A failure whose cause chain holds an [SQLException] is
 * not: on PostgreSQL such a failure inside the old export transaction aborted it and failed the export, and an
 * export that used to fail must not start succeeding with a Beleg missing. (A cancellation is rethrown by the
 * callers before they get here.)
 */
object PdfCollectionFailures {
    /** How deep the cause chain is searched; a chain longer than this is not one an `SQLException` hides in. */
    private const val MAX_CAUSE_DEPTH = 16

    /** True when [failure] is, or is caused by, an [SQLException]. */
    fun isCausedBySqlException(failure: Throwable): Boolean = generateSequence(failure) { it.cause }.take(MAX_CAUSE_DEPTH).any { it is SQLException }
}
