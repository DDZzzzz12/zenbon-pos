package org.example.project.features.matching.domain.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.features.matching.domain.models.OpenInvoiceRow
import org.example.project.features.matching.domain.models.OpenSalesInvoiceRow
import org.example.project.features.matching.domain.models.SettleableInstalmentRow

/**
 * The match ladder's candidates: reads of invoices, outgoing invoices, contract instalments and the parties
 * behind them, as records. Read-only; the residuals it filters on are written by the allocation code. Every
 * method runs inside the caller's transaction and never opens one. A fixed number of queries per call whatever
 * the row counts (`IN` lists are chunked).
 *
 * "Still open" is the allocation queue's definition, spelled once as `OpenResidual`'s SQL fragments:
 * `open_amount`, else `amount_due`, else the gross, above zero.
 */
interface MatchCandidateRepository {
    /**
     * Open, unpaid incoming invoices, due date ascending with the undated ones last, then id; at most [limit].
     * With [bookedFrom], those issued on or after it plus those with no issue date.
     */
    fun openInvoices(
        bookedFrom: LocalDateTime?,
        limit: Int,
    ): List<OpenInvoiceRow>

    /** Open `ISSUED` outgoing invoices, issue date then id; at most [limit]. With [bookedFrom], issued on or after it. */
    fun openSalesInvoices(
        bookedFrom: LocalDateTime?,
        limit: Int,
    ): List<OpenSalesInvoiceRow>

    /** Settleable instalments of active contracts, due date then id, both descending; at most [limit]. */
    fun settleableInstalments(limit: Int): List<SettleableInstalmentRow>

    /** The supplier whose party holds [iban] (lowest account id); null for a blank or unknown IBAN. */
    fun supplierIdForIban(iban: String?): Long?

    /** The supplier recording [creditorId] as its SEPA Creditor Identifier (lowest id); null for blank or unknown. */
    fun supplierIdForCreditorId(creditorId: String?): Long?

    /** Each known supplier's party `normalized_name`, keyed by supplier id. */
    fun supplierNormalizedNames(supplierIds: Collection<Long>): Map<Long, String>

    /** Each known debtor's party name as displayed (not normalised), keyed by debtor id. */
    fun debtorNames(debtorIds: Collection<Long>): Map<Long, String>
}
