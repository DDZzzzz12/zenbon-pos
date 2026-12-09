package org.example.project.features.document.data.service

import org.example.project.features.document.domain.repository.DocumentRecordRepository
import org.example.project.features.document.domain.repository.InvoiceRecordRepository
import org.slf4j.LoggerFactory

/**
 * Copies legacy `document_invoice_metadata` rows into the normalized invoice model. One-shot and
 * idempotent: a row whose document already has an invoice is skipped, so this is safe to run on
 * every start.
 *
 * The mapping itself lives in [LegacyInvoiceSync] and is shared with the live write path — this
 * class only owns the sweep and the skip-if-exists decision. Skipping is deliberate and specific
 * to startup: it keeps a boot cheap and stops the backfill rewriting rows it wrote on a previous
 * boot.
 *
 * Runs inside the caller's transaction (the boot sweep opens its own) and opens none, so a failure is
 * contained to it and server startup still proceeds. It is **all-or-nothing** on PostgreSQL: a failed
 * statement aborts that transaction and no partial progress is retained. The per-row catch records the
 * failing row's own document id in [BackfillReport.failed], because every repository statement runs
 * immediately and a failure surfaces in the row that caused it.
 */
class InvoiceBackfill(
    private val invoices: InvoiceRecordRepository,
    private val documents: DocumentRecordRepository,
) {
    private val logger = LoggerFactory.getLogger(InvoiceBackfill::class.java)
    private val sync = LegacyInvoiceSync(invoices)

    fun run(): BackfillReport {
        var migrated = 0
        var skippedExisting = 0
        val failed = mutableListOf<Long>()

        documents.allLegacyInvoiceMetadata().forEach { legacy ->
            val documentId = legacy.documentId
            try {
                if (invoices.firstBySourceDocument(documentId) != null) {
                    skippedExisting++
                } else {
                    sync.createFromLegacy(legacy)
                    migrated++
                }
            } catch (e: Exception) {
                logger.warn("Invoice backfill could not map document $documentId — leaving the legacy row in place", e)
                failed += documentId
            }
        }

        val report = BackfillReport(migrated, skippedExisting, failed)
        if (report.failed.isEmpty()) {
            logger.info(
                "Invoice backfill finished: migrated={}, skippedExisting={}, failed=0",
                report.migrated,
                report.skippedExisting,
            )
        } else {
            // ERROR, not INFO: the sweep is all-or-nothing in one transaction and document search
            // now reads the normalized model, so a non-empty `failed` means every pre-existing
            // document is missing from the vendor/invoice-number/amount filters, not just from the
            // DATEV export.
            logger.error(
                "Invoice backfill finished with {} unmapped legacy row(s) (document ids, {}) — " +
                    "the DATEV Eingangsrechnungen export is stale and document search by vendor name, invoice " +
                    "number or amount will not find pre-existing documents until this succeeds. " +
                    "migrated={}, skippedExisting={}",
                report.failed.size,
                report.failed,
                report.migrated,
                report.skippedExisting,
            )
        }
        return report
    }
}
