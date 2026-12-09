package org.example.project.features.supplier.data.service

import org.example.project.features.document.domain.repository.InvoiceRecordRepository
import org.slf4j.LoggerFactory

/**
 * Derives creditors from the `seller_*` data on invoices that have none yet.
 *
 * One-shot and idempotent: an invoice that already carries a `supplier_id` is skipped, so this is
 * safe to run on every start. The resolution itself is [SupplierResolver]'s, linked through
 * [InvoiceSupplierAssignment] — this class owns only
 * the sweep, so a backfilled row and a freshly parsed one get identical treatment.
 *
 * Must run **after** `InvoiceBackfill`, whose output it consumes.
 *
 * Runs inside the caller's transaction (the boot sweep opens its own) and opens none.
 */
class SupplierBackfill(
    private val invoices: InvoiceRecordRepository,
    private val assignment: InvoiceSupplierAssignment,
) {
    private val logger = LoggerFactory.getLogger(SupplierBackfill::class.java)

    fun run(): SupplierBackfillReport {
        var linked = 0
        var skippedAlreadyLinked = 0
        var skippedNoSeller = 0
        val failed = mutableListOf<Long>()

        invoices.findAll().forEach { invoice ->
            try {
                when {
                    invoice.supplierId != null -> skippedAlreadyLinked++
                    invoice.header.sellerName.isNullOrBlank() &&
                        invoice.header.sellerVatId.isNullOrBlank() &&
                        invoice.header.paymentIban.isNullOrBlank() -> skippedNoSeller++
                    else -> {
                        val outcome = assignment.assign(invoice)
                        if (outcome.supplier != null) linked++ else skippedNoSeller++
                    }
                }
            } catch (e: Exception) {
                logger.warn("Supplier backfill failed for invoice {}", invoice.id, e)
                failed += invoice.id
            }
        }

        if (linked > 0 || failed.isNotEmpty()) {
            logger.info(
                "Supplier backfill: {} linked, {} already linked, {} without a seller, {} failed",
                linked,
                skippedAlreadyLinked,
                skippedNoSeller,
                failed.size,
            )
        }
        return SupplierBackfillReport(linked, skippedAlreadyLinked, skippedNoSeller, failed)
    }
}
