package org.example.project.features.zBon.domain.repository

import org.example.project.features.zBon.domain.models.EmployeeTipPayoutRecord
import org.example.project.features.zBon.domain.models.NewEmployeeTipPayout

/**
 * The `employee_tip_payout` rows (append-only: inserted, never updated or deleted). Returns records, never
 * entities. Never opens a transaction: every call runs in the caller's.
 *
 * "Open" below means "not itself a reversal row" (`reverses_payout_id` null). It does NOT mean "not reversed": a
 * reversed payout is still found, so the caller can refuse it as already reversed through [reversalOf].
 */
interface EmployeeTipPayoutRepository {
    /** Inserts [payout]; @return the new row's id. */
    fun insert(payout: NewEmployeeTipPayout): Long

    /** Every row of closing [zBonId] (payouts, settlements and reversal rows), in id order. */
    fun ofClosing(zBonId: Long): List<EmployeeTipPayoutRecord>

    /** The id of the row linked to Kassenbuch entry [headerId] (a payout or a reversal row), or null. */
    fun idOfHeader(headerId: Long): Long?

    /** The non-reversal row of closing [zBonId] linked to Kassenbuch entry [headerId], or null. */
    fun openCashPayout(
        zBonId: Long,
        headerId: Long,
    ): EmployeeTipPayoutRecord?

    /** Row [payoutId] when it is a BANK_PAYROLL settlement of closing [zBonId] and not a reversal row, else null. */
    fun openSettlement(
        zBonId: Long,
        payoutId: Long,
    ): EmployeeTipPayoutRecord?

    /** The reversal row of payout [payoutId], or null while it is not reversed. */
    fun reversalOf(payoutId: Long): EmployeeTipPayoutRecord?
}
