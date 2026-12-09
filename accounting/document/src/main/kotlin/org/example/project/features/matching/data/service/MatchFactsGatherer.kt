package org.example.project.features.matching.data.service

import kotlinx.datetime.LocalDate
import kotlinx.datetime.atTime
import org.example.project.features.document.domain.models.BankTransactionOnAccount
import org.example.project.features.document.domain.repository.BankStatementRecordRepository
import org.example.project.features.matching.domain.models.OpenInvoiceRow
import org.example.project.features.matching.domain.models.OpenSalesInvoiceRow
import org.example.project.features.matching.domain.models.SettleableInstalmentRow
import org.example.project.features.matching.domain.repository.MatchCandidateRepository
import org.example.project.features.supplier.data.service.normalizeSupplierName
import java.math.BigDecimal

/**
 * Turns one bank transaction id into the facts and candidates the pure rankers consume.
 *
 * This is the only part of the match ladder that reads the database, through [MatchCandidateRepository] and
 * [BankStatementRecordRepository]. Everything below it — [InvoiceMatchRanker], [ContractMatchRanker],
 * [supplierNameSuggestions], [isEligible] — is a function over values, and stays that way because the loading
 * happens here.
 *
 * **Requires an ambient transaction** and never opens one; the service opens it. The Buchungsbeginn is
 * resolved before the caller's `tx.run`, because `BookkeepingStartService.cutoff()` is `suspend` (its own read
 * `tx.run`), and a suspend call
 * cannot sit inside a non-suspend transaction block — which is why [gather] takes it as a parameter rather than
 * reaching for the service.
 *
 * ## Eight queries, whatever the row counts
 *
 * 1. the transaction with its statement's account ([BankStatementRecordRepository.transactionOnAccount]),
 * 2. the counterparty IBAN's supplier — skipped when the transaction carries no IBAN,
 * 3. the supplier whose recorded `sepa_creditor_id` is the transaction's — skipped when there is none,
 * 4. the open invoices,
 * 5. the open sales invoices,
 * 6. the settleable instalments with their contracts,
 * 7. the invoice candidates' suppliers' normalised names — skipped when no candidate names a supplier,
 * 8. the sales-invoice candidates' debtors' names — skipped when no candidate names a debtor.
 *
 * Not one of them is per row: 7 and 8 are one batched `IN` read each (chunked at 500 ids, so one query up to
 * the 500-candidate bound).
 */
class MatchFactsGatherer(
    private val candidates: MatchCandidateRepository,
    private val statements: BankStatementRecordRepository,
) {
    /**
     * The facts for [transactionId], or null when no such transaction exists — which the endpoint
     * above turns into a 404. An *ineligible* transaction is not null: it is gathered like any
     * other, and [isEligible] is what silences it, so the caller can tell "no such row" apart from
     * "nothing to suggest".
     *
     * @param bookedFrom the Buchungsbeginn, already resolved by the caller. Null means no cut-off is
     *   set and nothing is filtered on that ground.
     */
    fun gather(
        transactionId: Long,
        bookedFrom: LocalDate?,
    ): MatchFacts? {
        val row = statements.transactionOnAccount(transactionId) ?: return null
        val transaction = row.toTransactionFacts()

        val invoiceCandidates = eligibleCandidates(openInvoiceCandidates(bookedFrom), bookedFrom)
        val salesInvoiceCandidates = openSalesInvoiceCandidates(bookedFrom)
        val contractRows = candidates.settleableInstalments(INSTALMENT_LIMIT)

        return MatchFacts(
            transaction = transaction,
            currency = row.transaction.currency,
            counterpartySupplierId = supplierForIban(transaction.counterpartyIban),
            sepaCreditorSupplierId = supplierForCreditorId(transaction.creditorId),
            invoiceCandidates = invoiceCandidates,
            contractCandidates = contractRows.map { it.toContractCandidate() },
            supplierNormalizedNames = normalizedNamesFor(invoiceCandidates.mapNotNull { it.supplierId }),
            contractNames = contractRows.associate { it.contractId to it.contractName },
            salesInvoiceCandidates = salesInvoiceCandidates,
            debtorNormalizedNames = debtorNormalizedNamesFor(salesInvoiceCandidates),
        )
    }

    /** `hasBankAccount` is the statement's account assignment: only its presence matters. */
    private fun BankTransactionOnAccount.toTransactionFacts(): TransactionFacts =
        TransactionFacts(
            id = transaction.id,
            valueDate = transaction.valueDate.date,
            amount = transaction.amount,
            creditDebit = transaction.creditDebit,
            counterpartyName = transaction.counterpartyName,
            counterpartyIban = transaction.counterpartyIban,
            remittanceUnstructured = transaction.remittanceUnstructured,
            remittanceStructuredRef = transaction.remittanceStructuredRef,
            endToEndId = transaction.endToEndId,
            accountServicerReference = transaction.accountServicerReference,
            mandateId = transaction.mandateId,
            creditorId = transaction.creditorId,
            reversalIndicator = transaction.reversalIndicator,
            hasBankAccount = bankAccountId != null,
            // V91's `duplicate_of_transaction_id`, written by StatementDuplicateMarker whenever an
            // overlapping statement re-delivers a transaction we already hold. Hardcoded `false`
            // until the banking merge landed the column, which left MatchEligibility's duplicate
            // guard as dead code and let a re-imported payment be suggested against — and paid
            // onto — an invoice it had already settled.
            isDuplicate = transaction.duplicateOfTransactionId != null,
        )

    /**
     * Who was paid. Matched exactly, as `SupplierRepository.findPartnerByIban` does — one query,
     * id only; when two parties hold the IBAN, the lowest `supplier_bank_account.id` wins.
     *
     * The account is resolved to its **party** and the party to its creditor role: an IBAN belongs
     * to the company, not to the creditor role, so `supplier_bank_account` hangs off the party.
     * There is no `supplier_bank_account.supplier_id` to read instead — the join through
     * `supplier.partner_id` is the only route from an IBAN to a creditor.
     */
    private fun supplierForIban(iban: String?): Long? = candidates.supplierIdForIban(iban)

    /**
     * Who is collecting under a mandate — a **different** question from [supplierForIban], answered
     * from what an operator recorded rather than from where the money went. Null on every
     * installation until somebody fills the column in, and signal 3 is correctly silent until then.
     */
    private fun supplierForCreditorId(creditorId: String?): Long? = candidates.supplierIdForCreditorId(creditorId)

    /**
     * The open invoices, mapped to values.
     *
     * `openAmount ?: amountDue ?: taxInclusiveTotal` is the same coalesce the queue and the writer
     * use: a NULL `open_amount` means no residual has been **computed**, not that nothing is owed,
     * and reading it as zero would drop every invoice imported since the last back-fill.
     */
    private fun openInvoiceCandidates(bookedFrom: LocalDate?): List<InvoiceCandidate> =
        candidates
            .openInvoices(bookedFrom = bookedFrom?.atTime(0, 0), limit = OPEN_INVOICE_LIMIT)
            .map { invoice ->
                InvoiceCandidate(
                    id = invoice.id,
                    invoiceNumber = invoice.invoiceNumber,
                    paymentReference = invoice.paymentReference,
                    supplierId = invoice.supplierId,
                    issueDate = invoice.issueDate?.date,
                    openAmount = invoice.effectiveOpenAmount(),
                    dueDate = invoice.dueDate?.date,
                )
            }

    private fun OpenInvoiceRow.effectiveOpenAmount(): BigDecimal? = openAmount ?: amountDue ?: taxInclusiveTotal

    /**
     * The open case-C invoices, mapped to values — the CREDIT ladder's candidates.
     *
     * The same coalesce as [openInvoiceCandidates]: a NULL `open_amount` on a freshly issued
     * STANDALONE invoice means nobody has computed a residual yet, not that nothing is owed.
     */
    private fun openSalesInvoiceCandidates(bookedFrom: LocalDate?): List<SalesInvoiceCandidate> =
        candidates
            .openSalesInvoices(bookedFrom = bookedFrom?.atTime(0, 0), limit = OPEN_INVOICE_LIMIT)
            .map { invoice ->
                SalesInvoiceCandidate(
                    id = invoice.id,
                    invoiceNumber = invoice.invoiceNumber,
                    paymentReference = invoice.paymentReference,
                    debtorId = invoice.debtorId,
                    issueDate = invoice.issueDate.date,
                    openAmount = invoice.effectiveOpenAmount(),
                    dueDate = invoice.dueDate?.date,
                )
            }

    private fun OpenSalesInvoiceRow.effectiveOpenAmount(): BigDecimal? = openAmount ?: amountDue ?: taxInclusiveTotal

    /**
     * Each candidate debtor's name, normalised on the fly for signal 6′.
     *
     * The name is the **party's**, read through the debtor role's join: identity lives on the
     * company, and since the creditor role carries no copy of its own the join is the only way there.
     * The same normaliser is still applied on the fly — the party does store a `normalized_name`,
     * but leaving the normalisation here keeps this signal reading the displayed name, which is
     * what an operator compares against.
     *
     * A candidate with no debtor id (a one-off guest) is absent from the map and skipped by that
     * signal, which is correct: there is no record to agree with. So is a debtor whose name normalises
     * to blank. One batched read for every candidate debtor, not one per debtor.
     */
    private fun debtorNormalizedNamesFor(salesInvoiceCandidates: List<SalesInvoiceCandidate>): Map<Long, String> =
        candidates
            .debtorNames(salesInvoiceCandidates.mapNotNull { it.debtorId })
            .mapValues { (_, name) -> normalizeSupplierName(name) }
            .filterValues { it.isNotBlank() }

    /**
     * An instalment of a contract an operator has left switched on, as the contract signals read it.
     *
     * A null `open_amount` is kept by the repository: nothing writes one until an allocation is made, so
     * treating it as settled would silence the contract signals entirely. [ContractMatchRanker] reads it the
     * same way. The expected amount is the instalment's own, else the contract's.
     */
    private fun SettleableInstalmentRow.toContractCandidate(): ContractCandidate =
        ContractCandidate(
            instalmentId = instalmentId,
            contractId = contractId,
            supplierId = supplierId,
            sepaMandateId = sepaMandateId,
            expectedAmount = expectedAmount ?: contractExpectedAmount,
            tolerancePct = tolerancePct,
            toleranceAbs = toleranceAbs,
            dueDate = dueDate.date,
            openAmount = openAmount,
        )

    /**
     * One query for every candidate's supplier, not one per candidate.
     *
     * Keyed by supplier id, because that is what the candidates carry, but the name comes off the
     * **party** — the creditor role has no `normalized_name` of its own, so the party's column is
     * the only one left, and reaching it costs the join to `business_partner`.
     */
    private fun normalizedNamesFor(supplierIds: List<Long>): Map<Long, String> {
        if (supplierIds.isEmpty()) return emptyMap()
        return candidates.supplierNormalizedNames(supplierIds)
    }

    private companion object {
        /**
         * How many open invoices one transaction is ranked against.
         *
         * A bound rather than an unbounded read: the endpoint answers a single click, and ranking
         * is a convenience. Five hundred open supplier invoices is already an unusual book, and
         * beyond it the far older ones are not what a payment made today settles — they sort last,
         * because the repository orders by due date ascending with the undated ones after.
         */
        const val OPEN_INVOICE_LIMIT = 500

        /**
         * How many settleable instalments one transaction is ranked against, newest due date first.
         *
         * `contract_instalment.open_amount` stays NULL until something is allocated against it, so
         * every instalment the generator has ever materialised counts as settleable. Newest-first
         * keeps the ones a recent payment could plausibly settle; an older one, unpaid for over
         * five hundred instalments, is a bookkeeping problem rather than a matching one.
         */
        const val INSTALMENT_LIMIT = 500
    }
}
