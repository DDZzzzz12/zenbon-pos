package org.example.project.features.statistics.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.bill.StornoReason
import org.example.project.core.domain.enums.bill.TipRecipient
import org.example.project.ecr.db.WindowBillFigures
import org.example.project.ecr.db.WindowBills
import org.example.project.ecr.db.WindowPayments
import org.example.project.money.Decimal
import org.example.project.money.sum

/**
 * THE bill predicates every statistics figure filters by, over the rows of `Statistics.sq` — the one definition, in
 * Kotlin, of what the former Exposed `Op`s said. Each rule is written once over the bill's columns and offered for the
 * two bill row shapes: [WindowBills] (the browse views) and [WindowBillFigures] (the sums).
 */
internal object StatisticsBillRules {
    fun attributedTime(bill: WindowBillFigures): LocalDateTime = bill.zbon_end_time ?: bill.end_time

    fun isActive(bill: WindowBillFigures): Boolean = active(bill.deleted_bill_id, bill.deleting_reason)

    fun isRevenue(bill: WindowBillFigures): Boolean = isActive(bill) && bill.clears_sales_invoice_id == null

    fun isReceivableClearing(bill: WindowBillFigures): Boolean = isActive(bill) && bill.clears_sales_invoice_id != null

    fun isRefundingStorno(bill: WindowBillFigures): Boolean = refundingStorno(bill.deleted_bill_id, bill.storno_reason)

    fun employeeTip(bill: WindowBillFigures): Decimal = employeeTip(bill.tip_recipient, bill.tips)

    /**
     * One revenue bill's contribution to the headline `totalRevenue`: what was paid, less the employee tip inside it.
     * The overview and the trend series both sum this, so the chart under the headline adds up to it (rt77).
     */
    fun revenue(bill: WindowBillFigures): Decimal = bill.paid_amount - employeeTip(bill)

    /**
     * The attributed time: the bill's Z-Bon close, or its own end while it is in no Z-Bon — the key the window
     * filters by and RECENT/OLDEST sort on.
     */
    fun attributedTime(bill: WindowBills): LocalDateTime = bill.zbon_end_time ?: bill.end_time

    /**
     * An active bill is neither a Storno reversal (deleted_bill_id set) nor a cancelled original (deleting_reason
     * set): the SQL-free twin of `DrawerCashDerivation.activeBills`, the Z-Bon's rule.
     */
    fun isActive(bill: WindowBills): Boolean = active(bill.deleted_bill_id, bill.deleting_reason)

    /** [isActive] for a payment, by its bill. */
    fun isActive(payment: WindowPayments): Boolean = active(payment.deleted_bill_id, payment.deleting_reason)

    /**
     * A revenue bill is an active bill that is not a receivable clearing. A clearing bill (clears_sales_invoice_id
     * set) collects the money for an outgoing invoice the till opened earlier ("auf Rechnung"); turnover arose when
     * that invoice was issued, so the Z-Bon leaves it out of `totalPosRevenue` and DSFinV-K exports it as a
     * Forderungsauflösung. Every REVENUE figure filters by this; TAKINGS figures (payment breakdowns, cash takings)
     * stay on [isActive], exactly as the Z-Bon's own Zahlungsarten lines keep it.
     */
    fun isRevenue(bill: WindowBills): Boolean = isActive(bill) && bill.clears_sales_invoice_id == null

    /** The active receivable clearings: Σ billAmount over them is the Z-Bon's `totalReceivableCleared`. */
    fun isReceivableClearing(bill: WindowBills): Boolean = isActive(bill) && bill.clears_sales_invoice_id != null

    /**
     * A Storno bill that handed money back. A Zahlartwechsel Storno refunds nothing — its sale is booked again at
     * once — so it is left out; the Z-Bon keeps it in its fiscal refund figure and breaks it out as "davon
     * Zahlartwechsel". A missing storno reason is an ordinary Storno.
     */
    fun isRefundingStorno(bill: WindowBills): Boolean = refundingStorno(bill.deleted_bill_id, bill.storno_reason)

    /**
     * The part of the bill's tip that is NOT turnover. An EMPLOYEE tip (TrinkgeldAN) is non-taxable and is not
     * turnover; an OWNER tip (TrinkgeldAG) is taxable turnover. `paidAmount` is the TENDERED total, so it carries the
     * tip either way — this is the part a revenue figure has to take back out. Keyed on the tip recipient alone,
     * deliberately not on `NonTaxableTipCarrier`: the tip is subtracted from `paidAmount`, which holds it exactly once
     * on every bill of either vintage, and the figure must reconcile with `ZBonServiceImpl`'s
     * `totalPosRevenue = Σ(billAmount − promotionAmount) + Σ tips where tipRecipient == OWNER`.
     */
    fun employeeTip(bill: WindowBills): Decimal = employeeTip(bill.tip_recipient, bill.tips)

    /**
     * Σ paidAmount less the employee tips inside it, over the revenue bills among [bills] — the revenue every grouped
     * browse card (table, session, employee) reports. The groups list every receipt of the window, Stornos included;
     * a Storno exactly negates its original, so counting the revenue bills only gives what netting every row gave —
     * except for a receivable clearing, which netting would count as revenue.
     */
    fun revenueExcludingEmployeeTips(bills: List<WindowBills>): Decimal {
        val revenue = bills.filter { isRevenue(it) }
        return revenue.map { it.paid_amount }.sum() - revenue.map { employeeTip(it) }.sum()
    }

    private fun active(
        deletedBillId: Long?,
        deletingReason: String?,
    ): Boolean = deletedBillId == null && deletingReason == null

    private fun refundingStorno(
        deletedBillId: Long?,
        stornoReason: String?,
    ): Boolean = deletedBillId != null && stornoReason != StornoReason.ZAHLARTWECHSEL.name

    private fun employeeTip(
        tipRecipient: String,
        tips: Decimal,
    ): Decimal = if (tipRecipient == TipRecipient.EMPLOYEE.name) tips else Decimal.ZERO
}
