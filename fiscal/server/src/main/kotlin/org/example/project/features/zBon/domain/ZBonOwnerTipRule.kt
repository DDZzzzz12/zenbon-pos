package org.example.project.features.zBon.domain

import org.example.project.core.domain.enums.bill.TipRecipient
import org.example.project.core.domain.enums.employee.EmployeeRole
import org.example.project.features.bill.domain.models.BillRecord
import org.example.project.features.zBon.domain.models.EmployeeZBonSummaryRecord
import org.example.project.features.zBon.domain.models.ZBonRecord
import org.example.project.utils.toBigDecimal
import java.math.BigDecimal
import java.util.UUID

/**
 * THE Z-Bon rule for whose tips are owner tips (TrinkgeldAG — taxed turnover, inside the revenue)
 * and whose are employee tips (TrinkgeldAN — not revenue).
 *
 * **Creation** decides by the bill's stored [BillRecord.tipRecipient], never by the closer's role. That
 * is the field the bill's VAT rows, the signed process data, the DSFinV-K export
 * (`tipRecipient == OWNER`) and Statistik (`employeeTipSumExpr`) all key off, and a Zahlartwechsel
 * preserves it across a role change. Deciding by the CURRENT role made `adminTip` and
 * `totalPosRevenue` disagree with the VAT rows and DSFinV-K as soon as an employee was promoted or
 * demoted between the sale and the closing. So a closing stores:
 *  - `ZBon.adminTip` = Σ tips of the OWNER bills ([ownerTips]), and it alone carries the owner tip;
 *  - each `EmployeeZBonSummary.tipAmount` = Σ tips of that employee's EMPLOYEE bills
 *    ([employeeTips]) — never an owner tip, whatever the employee's role.
 *
 * **Rendering** a stored closing therefore needs no rule for current rows: no summary carries an
 * owner tip. Closings created BEFORE this change stored ALL of an ADMIN closer's tips on that
 * admin's summary (and the same amount in `adminTip`). For those legacy closings only, and only
 * for rendering, [summaryCarriesOwnerTip] falls back to the role: see [isLegacyClosing].
 *
 * Every rule reads records.
 */
object ZBonOwnerTipRule {
    /** Whether a tip with [tipRecipient] is an owner tip. */
    fun isOwnerTip(tipRecipient: TipRecipient): Boolean = tipRecipient == TipRecipient.OWNER

    fun isOwnerTip(bill: BillRecord): Boolean = isOwnerTip(bill.tipRecipient)

    /** Σ tips of the OWNER bills among [bills] — the closing's `adminTip`. */
    fun ownerTips(bills: List<BillRecord>): BigDecimal = bills.filter { isOwnerTip(it) }.sumOf { it.tips.toBigDecimal() }

    /** Σ tips of the EMPLOYEE bills among [bills] — what an employee summary stores. */
    fun employeeTips(bills: List<BillRecord>): BigDecimal = bills.filterNot { isOwnerTip(it) }.sumOf { it.tips.toBigDecimal() }

    /**
     * True when [zBon] was created before summaries stopped carrying owner tips — LEGACY RENDERING
     * FALLBACK ONLY, never used when creating a closing. [summaries] are [zBon]'s employee summaries and [roleOf]
     * names each summary employee's role.
     *
     * Schema-free discriminator: a legacy closing's `adminTip` was, by construction, exactly the sum
     * of its ADMIN summaries' tips, so a non-zero `adminTip` equal to that sum marks one. Its known
     * limits, both confined to rendering: an admin demoted since a legacy closing is no longer
     * recognised (its owner tip is then listed as an employee tip, the pre-fix display); and a
     * current closing whose re-promoted admin's employee tips equal the owner tips to the cent would
     * be mistaken for legacy. Fiscal figures (`adminTip`, `totalPosRevenue`) are stored and never
     * re-derived, so neither limit can move them.
     */
    fun isLegacyClosing(
        zBon: ZBonRecord,
        summaries: List<EmployeeZBonSummaryRecord>,
        roleOf: (UUID) -> EmployeeRole,
    ): Boolean = isLegacyClosing(zBon.adminTipRevenue) { summaries.map { roleOf(it.employeeId) to it.tips } }

    /** Whether a summary of an employee with [role] carries an owner tip (only ever on a legacy closing's ADMIN rows). */
    fun summaryCarriesOwnerTip(
        role: EmployeeRole,
        legacyClosing: Boolean,
    ): Boolean = legacyClosing && role == EmployeeRole.ADMIN

    /** The body: [summaryTips] (role, tip per summary) is read only for a non-zero [adminTip], as the former entity form did. */
    private fun isLegacyClosing(
        adminTip: BigDecimal,
        summaryTips: () -> List<Pair<EmployeeRole, BigDecimal>>,
    ): Boolean {
        if (adminTip.signum() == 0) return false
        val adminRowTips = summaryTips().filter { it.first == EmployeeRole.ADMIN }.sumOf { it.second }
        return adminRowTips.compareTo(adminTip) == 0
    }
}
