package org.example.project.features.zBon.domain

import org.example.project.core.domain.enums.bill.TipRecipient
import org.example.project.features.bill.domain.models.BillRecord
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.payment.domain.models.PaymentRecord
import org.example.project.utils.toBigDecimal
import java.math.BigDecimal
import java.util.UUID

/**
 * The employee tips (TrinkgeldAN) of the still-open period, per employee — what the NEXT closing will
 * store as each `EmployeeZBonSummary.tipAmount`, and therefore what it may pay out inside itself (F58).
 *
 * One definition shared by the closing dialog's preview (`GET /api/z-bon/open-period-tips`), the
 * closing's up-front payout check and its binding in-transaction check, so the three cannot disagree.
 * The total is exactly [ZBonOwnerTipRule.employeeTips] over the employee's [DrawerCashDerivation.activeBills],
 * the expression `ZBonServiceImpl.createReport` stores; the bills are scoped exactly as
 * [DrawerCashDerivation.unbookedCashTakings] scopes them for the drawer count. Every function runs in the
 * caller's transaction; the employees are read through [employees].
 *
 * **Cash / card split — display only.** The payout always pays the employee's whole tip in cash from
 * the drawer; the drawer advances the card part, which reaches the bank with the card settlement. The
 * split tells the operator how much of the cash handed out was never in the drawer. Per bill, the card
 * part is the tip up to the bill's non-cash tender (a tip keyed on the card terminal is inside the card
 * payment), and the rest is cash. Nothing books on the split.
 */
class OpenPeriodTips(
    private val drawer: DrawerCashDerivation,
    private val employees: EmployeeRepository,
) {
    /** One employee's open-period employee tips. [cash] + [card] = [total]; [total] > 0. */
    data class Position(
        val employee: EmployeeRecord,
        val total: BigDecimal,
        val cash: BigDecimal,
        val card: BigDecimal,
    )

    /** The open period's positions, ordered by employee number. */
    fun current(): List<Position> {
        val active = drawer.activeBills(drawer.unclosedBills(drawer.openPeriodStart()))
        return of(active, drawer.paymentsByBill(active))
    }

    /**
     * The positions over [activeBills] — the closing passes its own active bills, so its check runs on
     * the very set its employee summaries are built from.
     */
    fun of(
        activeBills: List<BillRecord>,
        paymentsByBill: Map<Long, List<PaymentRecord>>,
    ): List<Position> =
        positionsOf(
            activeBills.map { bill ->
                TipBill(
                    employeeId = bill.employeeId,
                    tipRecipient = bill.tipRecipient,
                    tips = bill.tips.toBigDecimal(),
                    nonCash = paymentsByBill[bill.id].orEmpty().filter { !it.isCash }.sumOf { it.amount.toBigDecimal() },
                )
            },
        )

    private fun positionsOf(bills: List<TipBill>): List<Position> =
        bills
            .groupBy { it.employeeId }
            .map { (employeeId, own) ->
                // The very expression the closing stores on the employee's summary (ZBonOwnerTipRule.employeeTips).
                val employeeTipBills = own.filterNot { ZBonOwnerTipRule.isOwnerTip(it.tipRecipient) }
                val total = employeeTipBills.sumOf { it.tips }
                val card =
                    employeeTipBills
                        .sumOf { it.cardPart() }
                        .min(total.max(BigDecimal.ZERO))
                Triple(employeeId, total, card)
            }.filter { (_, total, _) -> total.signum() > 0 }
            .map { (employeeId, total, card) ->
                val employee = employees.getEmployeeById(employeeId) ?: error("Employee $employeeId of an open-period bill not found")
                Position(employee = employee, total = total, cash = total - card, card = card)
            }.sortedBy { it.employee.employeeNumber }

    /** One bill as the rule reads it, whatever form it was read in; [nonCash] is its non-cash tender. */
    private data class TipBill(
        val employeeId: UUID,
        val tipRecipient: TipRecipient,
        val tips: BigDecimal,
        val nonCash: BigDecimal,
    ) {
        /** The part of the tip tendered by card: the tip, capped at the bill's non-cash tender. */
        fun cardPart(): BigDecimal {
            if (nonCash.signum() <= 0 || tips.signum() <= 0) return BigDecimal.ZERO
            return tips.min(nonCash)
        }
    }
}
