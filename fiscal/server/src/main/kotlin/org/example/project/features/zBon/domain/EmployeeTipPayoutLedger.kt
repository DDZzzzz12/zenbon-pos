package org.example.project.features.zBon.domain

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.kassenbuch.KassenbuchLineKind
import org.example.project.core.domain.enums.zBon.TipPayoutMethod
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.kassenbuch.domain.repository.KassenbuchRecordRepository
import org.example.project.features.zBon.domain.models.EmployeeTipPayoutRecord
import org.example.project.features.zBon.domain.models.EmployeeZBonSummaryRecord
import org.example.project.features.zBon.domain.models.ZBonRecord
import org.example.project.features.zBon.domain.repository.EmployeeTipPayoutRepository
import org.example.project.features.zBon.domain.repository.ZBonSummaryRepository
import java.math.BigDecimal
import java.util.UUID

/**
 * THE rule for how much of a closing's employee tips (TrinkgeldAN) is still payable to whom.
 *
 * One definition shared by the Z-Bon detail (what the till offers to pay out) and the payout
 * booking (what it accepts), so the two cannot disagree. Every function runs in the caller's
 * transaction.
 *
 * **Tip total** = the employee's `EmployeeZBonSummary.tipAmount` — Σ tips of the bills whose stored
 * tip recipient is the employee, cash AND card ([ZBonOwnerTipRule.employeeTips]). A legacy
 * closing's ADMIN summary that carries the OWNER tip ([ZBonOwnerTipRule.summaryCarriesOwnerTip])
 * is turnover, not a tip held for staff, and counts as zero.
 *
 * **Paid out** = Σ payout rows − Σ reversal rows (`reverses_payout_id` set) for (closing, employee):
 * a reversed payout frees its amount again, append-only — no row is ever edited or deleted. Both
 * methods count: a [TipPayoutMethod.BANK_PAYROLL] settlement (F59) clears the open amount exactly as a
 * cash payout does, it just books no Kassenbuch entry.
 *
 * **Eligibility cut-over.** Only a closing whose Kassenbuch aggregate carries an
 * [KassenbuchLineKind.EMPLOYEE_TIP] line is payable. That line is what credits the tip to the
 * Durchlaufende-Posten account the payout debits; a closing created before the kind existed booked
 * its tips as a STANDARD 0 % line on a revenue account, so a payout against it would debit an
 * account the tip never reached — and its tips may well have been paid out by hand long ago.
 * Older closings therefore offer nothing and refuse a payout, rather than guessing.
 *
 * Everything is read as records: the closing's summaries through [summaries], the payout rows through [payouts], the
 * closing's entries, their lines and the payouts' Beleg numbers through [records], the employees through [employees].
 */
class EmployeeTipPayoutLedger(
    private val summaries: ZBonSummaryRepository,
    private val payouts: EmployeeTipPayoutRepository,
    private val records: KassenbuchRecordRepository,
    private val employees: EmployeeRepository,
) {
    /**
     * One booked payout as the till lists it, with whether it has since been reversed. A
     * [TipPayoutMethod.BANK_PAYROLL] settlement has no Kassenbuch entry: [kassenbuchHeaderId] and
     * [belegNr] are null.
     */
    data class Record(
        val payoutId: Long,
        val kassenbuchHeaderId: Long?,
        val belegNr: String?,
        val amount: BigDecimal,
        val createdAt: LocalDateTime,
        val reversed: Boolean,
        val method: TipPayoutMethod,
    )

    /** One employee's position in one closing. */
    data class Position(
        val employee: EmployeeRecord,
        val tipTotal: BigDecimal,
        val paidOut: BigDecimal,
        val records: List<Record> = emptyList(),
    ) {
        val remaining: BigDecimal get() = tipTotal - paidOut
    }

    /** Whether [zBon]'s tips can be paid out through the ledger at all — see the class KDoc. */
    fun isPayable(zBon: ZBonRecord): Boolean {
        val aggregateIds =
            records
                .findHeaders(records.idsOfZBon(zBon.id))
                .values
                .filter { it.isZbonAggregate }
                .map { it.id }
        if (aggregateIds.isEmpty()) return false
        return records.linesOf(aggregateIds).values.any { lines -> lines.any { it.kind == KassenbuchLineKind.EMPLOYEE_TIP } }
    }

    /**
     * Every employee with a non-zero employee tip in [zBon], with what is still payable and the
     * payouts booked so far. Empty for a closing that is not [isPayable]. Ordered by employee number.
     * [closingSummaries] are [zBon]'s employee summaries, read here unless the caller holds them.
     */
    fun positions(
        zBon: ZBonRecord,
        closingSummaries: List<EmployeeZBonSummaryRecord> = summaries.employeeSummariesOf(zBon.id),
    ): List<Position> {
        if (!isPayable(zBon)) return emptyList()
        val staff = closingSummaries.map { it.employeeId }.distinct().associateWith(::employeeOf)
        val legacyClosing = ZBonOwnerTipRule.isLegacyClosing(zBon, closingSummaries) { staff.getValue(it).role }
        val rows = payouts.ofClosing(zBon.id)
        val belegNrs = belegNrsOf(rows)
        val reversedIds = rows.mapNotNull { it.reversesPayoutId }.toSet()
        return closingSummaries
            .filterNot { ZBonOwnerTipRule.summaryCarriesOwnerTip(staff.getValue(it.employeeId).role, legacyClosing) }
            .filter { it.tips.signum() > 0 }
            .map { summary ->
                val employee = staff.getValue(summary.employeeId)
                val own = rows.filter { it.employeeId == employee.id }
                val paid = own.filter { it.reversesPayoutId == null }.sumOf { it.amount }
                val reversed = own.filter { it.reversesPayoutId != null }.sumOf { it.amount }
                Position(
                    employee = employee,
                    tipTotal = summary.tips,
                    paidOut = paid - reversed,
                    records =
                        own
                            .filter { it.reversesPayoutId == null }
                            .map { it.toRecord(reversed = it.id in reversedIds, belegNrs = belegNrs) },
                )
            }.sortedBy { it.employee.employeeNumber }
    }

    /** [employeeId]'s position in [zBon], or null when they hold no payable employee tip there. */
    fun positionOf(
        zBon: ZBonRecord,
        employeeId: UUID,
    ): Position? = positions(zBon).firstOrNull { it.employee.id == employeeId }

    /** A summary's employee: the summary's foreign key makes a missing row unreachable. */
    private fun employeeOf(id: UUID): EmployeeRecord = employees.getEmployeeById(id) ?: error("Employee $id of a Z-Bon summary not found")

    /** The Beleg number of every Kassenbuch entry [rows] link to, in one batch. */
    private fun belegNrsOf(rows: List<EmployeeTipPayoutRecord>): Map<Long, String> =
        records
            .findHeaders(rows.mapNotNull { it.kassenbuchHeaderId })
            .mapValues { (_, header) -> header.belegNr }

    /** A linked entry that is not found reads as an empty Beleg number, as the entity lookup did. */
    private fun EmployeeTipPayoutRecord.toRecord(
        reversed: Boolean,
        belegNrs: Map<Long, String>,
    ) = Record(
        payoutId = id,
        kassenbuchHeaderId = kassenbuchHeaderId,
        belegNr = kassenbuchHeaderId?.let { belegNrs[it].orEmpty() },
        amount = amount,
        createdAt = createdAt,
        reversed = reversed,
        method = method,
    )
}
