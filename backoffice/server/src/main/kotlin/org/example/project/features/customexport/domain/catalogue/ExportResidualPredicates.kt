package org.example.project.features.customexport.domain.catalogue

import org.example.project.core.domain.enums.salesinvoice.SalesInvoiceStatus
import org.example.project.features.customexport.domain.catalogue.ExportPredicate.And
import org.example.project.features.customexport.domain.catalogue.ExportPredicate.Eq
import org.example.project.features.customexport.domain.catalogue.ExportPredicate.IsNull
import org.example.project.features.customexport.domain.catalogue.ExportPredicate.Or
import org.example.project.features.customexport.domain.catalogue.ExportPredicate.Positive

/**
 * The "Nur offene" cascades, restated once for the export as [ExportPredicate]s.
 *
 * The definitions live in `:accounting-data` — `OpenResidual.SALES_INVOICE_OPEN_SQL` and
 * `OpenResidual.INVOICE_OPEN_SQL` — as the SQL fragments accounting's shared queries write
 * (`AllocationQueue.sq`, `SalesInvoice.sq`, `MatchCandidates.sq`). The export cannot use those: its
 * runner renders its own SQL from [ExportPredicate]s. So they are restated here, **term for term**, and
 * `ExportResidualPredicatesTest` and `ExportResidualParityContract` (SQLite, Postgres) prove on
 * fixture rows covering every level of the cascade that the restatement and the shared queries select
 * the same rows. Change one only together with the other; those tests are what notice when they drift.
 *
 * The cascade: `open_amount`, else `amount_due`, else the gross. The fallback moves on only when a
 * column is **unstated** (NULL), never when it states a zero — an invoice settled to
 * `open_amount = 0` is closed, and falling through that zero would resurrect it as fully unpaid.
 */
object ExportResidualPredicates {
    /** The residual half of `OpenResidual.SALES_INVOICE_OPEN_SQL`: an outgoing invoice that still owes us something. */
    val salesInvoiceStillOpen: ExportPredicate = stillOpen("sales_invoice")

    /** The status half of `OpenResidual.SALES_INVOICE_OPEN_SQL`: `status = ISSUED`, a live obligation lifecycle-wise. */
    val salesInvoiceIssued: ExportPredicate = Eq("sales_invoice", "status", SalesInvoiceStatus.ISSUED.name)

    /** The residual half of `OpenResidual.INVOICE_OPEN_SQL`: an incoming invoice we still owe something on. */
    val invoiceStillOpen: ExportPredicate = stillOpen("invoice")

    /**
     * The booking half of `OpenResidual.INVOICE_OPEN_SQL`: not yet paid by us. Requires `invoice_booking` in the query — an
     * invoice with no booking row is unpaid, which a left join expresses as a NULL `paid_at`.
     */
    val invoiceUnpaid: ExportPredicate = IsNull("invoice_booking", "paid_at")

    private fun stillOpen(table: String): ExportPredicate =
        Or(
            listOf(
                Positive(table, "open_amount"),
                And(
                    listOf(
                        IsNull(table, "open_amount"),
                        Or(
                            listOf(
                                Positive(table, "amount_due"),
                                And(listOf(IsNull(table, "amount_due"), Positive(table, "tax_inclusive_total"))),
                            ),
                        ),
                    ),
                ),
            ),
        )
}
