/**
 * What the drawer took in cash from a set of bills — the closing's own rule, shared with the
 * pre-closing drawer count.
 *
 * Cash sales reach the Kassenbuch only as the closing's CASH_SALE aggregate, so between two
 * closings the drawer holds the book balance PLUS these takings. `ZBonServiceImpl.createReport`
 * derives the aggregate's amount from exactly this; `KassenbuchServiceImpl.recordCashCount`
 * derives the expected drawer content from exactly this. One definition, so a count taken
 * minutes before the closing can never disagree with the closing about what the drawer should
 * hold — two hand-written copies would drift the first time the derivation changes, as it did
 * once already when cash clearings (4c-2c) joined it. Found on the 2026-09-11 upgrade rehearsal:
 * the count compared against the bare book and signed the day's takings as a phantom
 * CASH_SURPLUS, which the closing's Geldtransit then carried to the safe on top of the takings.
 *
 * This class reads the bills as records through its repositories, in the caller's transaction.
 */
package org.example.project.features.zBon.domain

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.bill.PaymentStatus
import org.example.project.features.bill.domain.models.BillRecord
import org.example.project.features.bill.domain.models.BillVatDetailRecord
import org.example.project.features.bill.domain.repository.BillRepository
import org.example.project.features.bill.domain.repository.BillVatDetailRepository
import org.example.project.features.bill.domain.service.BillInvoiceLink
import org.example.project.features.payment.domain.models.PaymentRecord
import org.example.project.features.payment.domain.repository.PaymentRepository
import org.example.project.features.zBon.domain.repository.ZBonRecordRepository
import org.example.project.utils.NonTaxableTipCarrier
import org.example.project.utils.toBigDecimal
import java.math.BigDecimal

class DrawerCashDerivation(
    private val bills: BillRepository,
    private val vatDetails: BillVatDetailRepository,
    private val payments: PaymentRepository,
    private val zBons: ZBonRecordRepository,
    /** Names the original bill behind a clearing bill's invoice (accounting port); see [derive]. */
    private val invoices: BillInvoiceLink,
) {
    /** The bill-derived figures the aggregate CASH_SALE entry is built from. */
    data class Takings(
        /** Gross revenue over the active bills' VAT details — the aggregate's positive lines. */
        val revenueGross: BigDecimal,
        /**
         * Non-cash tender of SALE bills, per payment type, in first-encounter order — the aggregate's negative lines.
         * Clearing legs are excluded on purpose: a card clearing was never revenue, so it must
         * not be subtracted from the drawer (4c-2c).
         */
        val saleNonCashByType: Map<PaymentTypeKey, BigDecimal>,
        /**
         * Cash taken by clearing bills (Forderungsausgleich): not revenue, but in the drawer —
         * split by the **receivable tender that OPENED** each settled invoice, in first-encounter order.
         *
         * The key is deliberately the opening tender, never the cash the clearing itself brought
         * in: it is what lets the Kassenbuch line resolve its DATEV contra account through the same
         * `mapping.paymentTypes` cell the invoice's opening `NON_CASH_PAYMENT` leg booked through,
         * so settling a receivable clears exactly the account opening it debited. A cash tender has
         * no cell in that map at all, so keying on it would resolve nothing.
         *
         * A null key means the opening tender could not be determined (no linked original bill, or
         * an original whose receivable legs name more than one tender). Those keep today's
         * behaviour — a line with no `paymentTypeId`, which the export still refuses — rather than
         * guessing an account; see [receivableTenderOf].
         */
        val clearingCashByReceivableTender: Map<PaymentTypeKey?, BigDecimal>,
        /**
         * Non-taxable EMPLOYEE tips (TrinkgeldAN) of the SALE bills, which are NOT in
         * [revenueGross]: P1.1 stopped storing them as 0 % `BillVatDetail` rows because a tip is
         * not turnover. The money is still in the drawer, and the bill's payments still tender it,
         * so it must be added back or the closing understates the till by the tip.
         *
         * SALE bills only. A clearing bill's cash leg enters through [clearingCash], which sums the
         * whole cash payment — tip included — so adding it again there would double-count it.
         *
         * An OWNER tip (TrinkgeldAG) is taxed into the item rates and is therefore already inside
         * [revenueGross]; [org.example.project.utils.NonTaxableTipCarrier] returns ZERO for it, and
         * for a pre-P1.1 bill whose tip is still a 0 % row. That discrimination is exactly why this
         * routes through the carrier instead of reading `bill.tips` directly.
         */
        val nonTaxableTips: BigDecimal,
    ) {
        val totalNonCashWithdrawals: BigDecimal
            get() = saleNonCashByType.values.fold(BigDecimal.ZERO) { acc, v -> acc + v }

        /**
         * The whole day's clearing cash, whatever it was opened under. Derived from
         * [clearingCashByReceivableTender] so the per-tender split cannot disagree with the total
         * the drawer actually holds — [netCashAmount] is a function of THIS, which is why splitting
         * the clearing line per tender leaves the signed payload untouched.
         */
        val clearingCash: BigDecimal
            get() = clearingCashByReceivableTender.values.fold(BigDecimal.ZERO) { acc, v -> acc + v }

        /**
         * What the drawer gained: gross revenue less non-cash tender, plus cash clearings, plus the
         * non-taxable tips that are tendered but are not revenue.
         */
        val netCashAmount: BigDecimal
            get() = revenueGross - totalNonCashWithdrawals + clearingCash + nonTaxableTips
    }

    /**
     * Where the open period starts: the end of the closing with the highest id, any shop — exactly where
     * `ZBonPeriods.startOf` starts the next report. Null before the first closing.
     */
    fun openPeriodStart(): LocalDateTime? = zBons.latestById()?.endTime

    /** Bills not yet attributed to a closing, started after [since] — all of them when null. Id order. */
    fun unclosedBills(since: LocalDateTime?): List<BillRecord> = bills.unclosedSince(since)

    /**
     * The bills whose money is in the drawer: real (not training), not storno'd and not the
     * cancelled original.
     */
    fun activeBills(bills: List<BillRecord>): List<BillRecord> = bills.filter { isActive(it.isTraining, it.deletingReason, it.deletedBillId) }

    /**
     * The [activeBills] that are turnover: every one but the receivable clearings. A clearing
     * (`clearsSalesInvoiceId` set) collects the money for an outgoing invoice issued earlier — the
     * turnover arose on the invoice's original bill — so it is in the drawer and the Zahlungsarten,
     * never in an Umsatz figure. THE server rule; `StatisticsRepositoryImpl.revenueBillOp` is its SQL
     * twin and the shared `BillActiveRevenue` its client twin.
     */
    fun saleBills(activeBills: List<BillRecord>): List<BillRecord> = activeBills.filter { it.clearsSalesInvoiceId == null }

    /** The [activeBills] that clear a receivable — the complement of [saleBills]. */
    fun clearingBills(activeBills: List<BillRecord>): List<BillRecord> = activeBills.filter { it.clearsSalesInvoiceId != null }

    /** One read for every bill's VAT details, each bill's rows in id order. */
    fun vatDetailsByBill(bills: List<BillRecord>): Map<Long, List<BillVatDetailRecord>> =
        if (bills.isEmpty()) emptyMap() else vatDetails.byBills(bills.map { it.id })

    /** One read for every bill's payments, each bill's rows in id order. */
    fun paymentsByBill(bills: List<BillRecord>): Map<Long, List<PaymentRecord>> = if (bills.isEmpty()) emptyMap() else payments.byBills(bills.map { it.id })

    /**
     * The derivation itself, over [activeBills] and their batch-read children.
     *
     * [originalBillOf] names the ORIGINAL bill behind a clearing bill's invoice, or null — normally
     * [BillInvoiceLink.originalBillIdOfClearing]. It only decides the KEYS of
     * [Takings.clearingCashByReceivableTender], and is asked only for a clearing bill that took cash.
     */
    fun derive(
        activeBills: List<BillRecord>,
        vatDetailsByBill: Map<Long, List<BillVatDetailRecord>>,
        paymentsByBill: Map<Long, List<PaymentRecord>>,
        originalBillOf: (BillRecord) -> Long?,
    ): Takings =
        takingsOf(
            activeBills.map { bill ->
                val vat = vatDetailsByBill[bill.id].orEmpty()
                val tendered = paymentsByBill[bill.id].orEmpty()
                BillCash(
                    vatTotals = vat.map { it.totalAmount.toBigDecimal() },
                    payments = tendered.map { Tender(PaymentTypeKey(it.paymentTypeId, it.paymentTypeName), it.isCash, it.amount.toBigDecimal()) },
                    nonTaxableTip = { nonTaxableTipOf(bill, vat) },
                    isClearing = bill.clearsSalesInvoiceId != null,
                    receivableTender = { receivableTenderOf(bill, originalBillOf) },
                )
            },
        )

    /** [derive] with the accounting answer for the clearings' opening tender. */
    fun derive(
        activeBills: List<BillRecord>,
        vatDetailsByBill: Map<Long, List<BillVatDetailRecord>>,
        paymentsByBill: Map<Long, List<PaymentRecord>>,
    ): Takings = derive(activeBills, vatDetailsByBill, paymentsByBill, invoices::originalBillIdOfClearing)

    /**
     * Cash the drawer has taken from bills not yet closed — what the next closing's CASH_SALE
     * aggregate will book. The period starts where the last closing ended ([openPeriodStart]).
     *
     * Only [Takings.netCashAmount] is read, and it sums [Takings.clearingCashByReceivableTender]'s
     * VALUES whatever their keys, so the opening tender is not looked up here ([NO_TENDER_LOOKUP]):
     * the figure is the one the closing derives, without one invoice and one bill read per clearing.
     */
    fun unbookedCashTakings(): BigDecimal {
        val active = activeBills(unclosedBills(openPeriodStart()))
        return derive(active, vatDetailsByBill(active), paymentsByBill(active), NO_TENDER_LOOKUP).netCashAmount
    }

    /** The carrier's value form over the batch-read VAT rows: the single "tip outside the VAT breakdown" rule. */
    private fun nonTaxableTipOf(
        bill: BillRecord,
        vat: List<BillVatDetailRecord>,
    ): BigDecimal =
        NonTaxableTipCarrier.outsideVatDetails(
            tipRecipient = bill.tipRecipient,
            tips = bill.tips.toBigDecimal(),
            paidAmount = bill.paidAmount.toBigDecimal(),
            vatTotals = vat.map { it.totalAmount.toBigDecimal() },
        )

    /**
     * The payment type that OPENED the receivable [clearingBill] settles — the `createsReceivable`
     * leg of the ORIGINAL sale, never the cash the clearing itself tendered.
     *
     * That is the account the settlement must clear: the original sale already booked this tender
     * as a `NON_CASH_PAYMENT` line through `mapping.paymentTypes`, so the clearing's contra is the
     * same cell. Routing it anywhere else double-counts (`income[*][*]` re-books revenue the sale
     * already booked) or asserts something untrue (`special[GELDTRANSIT]` claims the money came
     * from the bank, leaving the debtor open forever).
     *
     * Reads the original's completed payments — the same definition `SalesInvoiceServiceImpl` uses
     * to decide an invoice's receivable share.
     *
     * @return null when the invoice has no linked original bill, when that bill has no receivable
     *   leg, or when its receivable legs name MORE THAN ONE tender. The last case is left
     *   unresolved on purpose: splitting one clearing across several opening tenders has no ground
     *   truth in the data, and inventing a split would put a plausible wrong account in the ledger,
     *   where nothing downstream flags it. An unresolved line keeps today's behaviour — the export
     *   refuses it — which is recoverable; a wrong booking is not.
     */
    private fun receivableTenderOf(
        clearingBill: BillRecord,
        originalBillOf: (BillRecord) -> Long?,
    ): PaymentTypeKey? {
        val originalBillId = originalBillOf(clearingBill) ?: return null
        val original = bills.findRecord(originalBillId) ?: return null
        return payments
            .byBill(original.id)
            .filter { it.paymentStatus == PaymentStatus.COMPLETED }
            .filter { it.createsReceivable }
            .map { PaymentTypeKey(it.paymentTypeId, it.paymentTypeName) }
            .distinctBy { it.id }
            .singleOrNull()
    }

    /** One tender of a bill, whatever form the bill was read in. */
    internal data class Tender(
        val type: PaymentTypeKey,
        val isCash: Boolean,
        val amount: BigDecimal,
    )

    /**
     * One active bill as the derivation reads it, whatever form it was read in. [nonTaxableTip] and
     * [receivableTender] are evaluated only where the rule needs them (a sale bill; a clearing that took cash), so
     * neither form reads more than the rule asks for.
     */
    internal class BillCash(
        val vatTotals: List<BigDecimal>,
        val payments: List<Tender>,
        val nonTaxableTip: () -> BigDecimal,
        val isClearing: Boolean,
        val receivableTender: () -> PaymentTypeKey?,
    )

    companion object {
        /** For callers that read only [Takings.netCashAmount], which does not depend on the opening tender. */
        private val NO_TENDER_LOOKUP: (BillRecord) -> Long? = { null }

        /** Whether a bill's money is in the drawer: real (not training), not storno'd and not the cancelled original. */
        internal fun isActive(
            isTraining: Boolean,
            deletingReason: String?,
            deletedBillId: Long?,
        ): Boolean = !isTraining && deletingReason == null && deletedBillId == null

        /** THE reduction behind [derive]. */
        internal fun takingsOf(activeBills: List<BillCash>): Takings {
            // A clearing bill takes money for a sale ALREADY booked, so it is not revenue and the
            // drawer derivation cannot express it: split it out, keep only its cash leg.
            val clearingBills = activeBills.filter { it.isClearing }
            val saleBills = activeBills.filterNot { it.isClearing }

            // Scope asymmetry, deliberate and value-identical today: `revenueGross` sums the active bills
            // while `nonTaxableTips` below sums the sale bills. A clearing bill contributes nothing to
            // either — `SalesInvoiceServiceImpl` builds it with NO BillVatDetail rows and `tips = ZERO`
            // — so the wider scope here adds no revenue and the narrower scope below drops no tip.
            // The sale bills are nonetheless the correct scope for the tip: a clearing bill's cash enters
            // through `clearingCash`, which sums the WHOLE cash payment, so a clearing tip counted here
            // too would be double-counted the day clearing bills start carrying one.
            val revenueGross = activeBills.flatMap { it.vatTotals }.sumOf { it }
            val nonTaxableTips = saleBills.sumOf { it.nonTaxableTip() }
            val saleNonCashByType =
                saleBills
                    .flatMap { it.payments }
                    .filter { !it.isCash }
                    .groupBy { it.type }
                    .mapValues { (_, ps) -> ps.sumOf { it.amount } }
            // Grouped by the tender that OPENED each settled invoice, not flattened to one total: the
            // Kassenbuch line built from this needs a paymentTypeId to resolve its DATEV contra account
            // at all. Summing first and asking later is exactly what could not be undone — the
            // breakdown is gone by the time the line is built. The SUM is unchanged either way, which
            // is what keeps netCashAmount (and therefore the signed payload) byte-identical.
            val clearingCashByReceivableTender =
                clearingBills
                    .mapNotNull { bill ->
                        val cash = bill.payments.filter { it.isCash }
                        if (cash.isEmpty()) null else bill.receivableTender() to cash.sumOf { it.amount }
                    }.groupBy({ it.first }, { it.second })
                    .mapValues { (_, amounts) -> amounts.fold(BigDecimal.ZERO) { acc, v -> acc + v } }
            return Takings(revenueGross, saleNonCashByType, clearingCashByReceivableTender, nonTaxableTips)
        }
    }
}
