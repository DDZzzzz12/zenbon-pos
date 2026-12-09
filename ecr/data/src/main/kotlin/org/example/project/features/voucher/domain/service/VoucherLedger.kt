package org.example.project.features.voucher.domain.service

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.voucher.VoucherInvalidationSource
import org.example.project.features.voucher.domain.models.NewVoucherRedeem
import org.example.project.features.voucher.domain.models.VoucherDebit
import org.example.project.features.voucher.domain.models.VoucherRecord
import org.example.project.features.voucher.domain.models.VoucherRedeemRecord
import org.example.project.features.voucher.domain.repository.VoucherRedeemRepository
import org.example.project.features.voucher.domain.repository.VoucherRepository
import org.example.project.money.Decimal
import java.sql.SQLException

/**
 * Every write the bill and order paths make to a voucher row and its redemptions: debit, redemption
 * insert, Storno reversal with balance restore, invalidation of an unused voucher, and re-linking a
 * voucher to a duplicated order line. Non-suspend: it runs on the caller's transaction and opens none.
 *
 * A balance change (debit or credit) is a compare-and-set, not a row lock: read the balance, compute the
 * new one here in [Decimal], and `UPDATE … WHERE remaining_value = <the balance read>`. A row lock
 * (`FOR UPDATE`) excludes every writer of the row; an advisory lock would exclude only the writers that
 * take it, whereas the compare-and-set detects any concurrent balance change without
 * anyone's cooperation, on every engine, and a writer of another column (the Z-Bon's `zbon_id`) does not
 * conflict. Outcomes match waiting on the lock:
 * - PostgreSQL READ COMMITTED: a concurrent `UPDATE` waits on the row, re-evaluates its `WHERE` after the
 *   first commit and changes nothing; the re-read sees the committed balance and the change is retried on
 *   it, at most [MAX_ATTEMPTS] times.
 * - REPEATABLE_READ (bill create, rebook, Storno): PostgreSQL rejects the second `UPDATE` with a
 *   serialization failure, which propagates untouched for the bill's retry to run on a fresh snapshot. A miss
 *   whose re-read still shows the balance it expected means a snapshot that cannot see the change; it fails
 *   at once with the same serialization failure instead of retrying a comparison that cannot succeed.
 * - SQLite: writers are serialised at `BEGIN IMMEDIATE`, so a change always reads the committed balance.
 *
 * Invalidation is a single conditional `UPDATE` ([VoucherRepository.invalidateIfUnused]), so its "still
 * unused" guard cannot be separated from its write by a concurrent debit either.
 */
class VoucherLedger(
    private val vouchers: VoucherRepository,
    private val redeems: VoucherRedeemRepository,
    private val now: () -> LocalDateTime,
) {
    /** The voucher numbered exactly [voucherNumber], or null. */
    fun findByNumber(voucherNumber: String): VoucherRecord? = vouchers.findByNumber(voucherNumber)

    /**
     * Takes [amount] off voucher [voucherId]: [VoucherDebit.Insufficient] (nothing written) when its balance
     * does not cover it, else [VoucherDebit.Debited] with the row as stored. Reaching exactly zero stamps
     * `fully_redeemed_at` once; a voucher already stamped keeps its stamp.
     */
    fun debit(
        voucherId: Long,
        amount: Decimal,
    ): VoucherDebit {
        val (voucher, written) =
            checkNotNull(
                changeBalance(voucherId) { current ->
                    if (current.remainingValue < amount) {
                        null
                    } else {
                        val remaining = current.remainingValue - amount
                        remaining to fullyRedeemedAt(current, remaining)
                    }
                },
            ) { "voucher $voucherId does not exist" }
        return if (written) VoucherDebit.Debited(voucher) else VoucherDebit.Insufficient(voucher.remainingValue)
    }

    /**
     * Puts [amount] back onto voucher [voucherId] and clears `fully_redeemed_at`; returns the row as stored,
     * or null for an unknown voucher.
     */
    fun credit(
        voucherId: Long,
        amount: Decimal,
    ): VoucherRecord? = changeBalance(voucherId) { current -> (current.remainingValue + amount) to null }?.first

    /** Records [new], stamped now, and returns it as stored. Changes no balance. */
    fun recordRedemption(new: NewVoucherRedeem): VoucherRedeemRecord = redeems.create(new)

    /**
     * The Storno of the redemptions on [paymentIds]: each one's amount is credited back to its voucher when
     * [restoreBalances] (false for a training bill, which never debited a real balance) and it has a voucher
     * row, then all of them are stamped reversed by [reverseBillId]. Returns the number of redemptions
     * reversed; payments without one are skipped.
     */
    fun reverseRedemptions(
        paymentIds: Collection<Long>,
        reverseBillId: Long,
        restoreBalances: Boolean,
    ): Int {
        val redemptions = redeems.byPaymentIds(paymentIds).values
        if (restoreBalances) {
            redemptions.forEach { redemption -> redemption.voucherId?.let { credit(it, redemption.redeemAmount) } }
        }
        return redeems.markReversed(redemptions.map { it.id }, reverseBillId)
    }

    /** The voucher sold on each of [orderItemIds] that has one (the lowest id per item), keyed by item id. */
    fun vouchersForItems(orderItemIds: Collection<Long>): Map<Long, VoucherRecord> = vouchers.byOrderItemIds(orderItemIds)

    /**
     * Invalidates voucher [voucherId] with [reason] and [source] if it is still ACTIVE and unspent (balance
     * equal to its original value). True iff it was invalidated now.
     */
    fun invalidateIfUnused(
        voucherId: Long,
        reason: String,
        source: VoucherInvalidationSource,
    ): Boolean = vouchers.invalidateIfUnused(voucherId, reason, source)

    /** Moves voucher [voucherId] onto order line [orderItemId] (the line duplicated for re-billing). */
    fun relink(
        voucherId: Long,
        orderItemId: Long,
    ): Boolean = vouchers.relinkOrderItem(voucherId, orderItemId)

    /**
     * The compare-and-set loop behind [debit] and [credit]. [next] maps the balance read to the new
     * (balance, `fully_redeemed_at`), or null to write nothing. Returns the voucher as stored and whether it
     * was written, or null for an unknown voucher.
     */
    private inline fun changeBalance(
        voucherId: Long,
        next: (VoucherRecord) -> Pair<Decimal, LocalDateTime?>?,
    ): Pair<VoucherRecord, Boolean>? {
        var missed: Decimal? = null
        repeat(MAX_ATTEMPTS) {
            val current = vouchers.findById(voucherId) ?: return null
            if (missed != null && current.remainingValue.compareTo(missed) == 0) throw invisibleChange(current)
            val (remaining, fullyRedeemedAt) = next(current) ?: return current to false

            if (vouchers.compareAndSetBalance(voucherId, current.remainingValue, remaining, fullyRedeemedAt)) {
                val stored = checkNotNull(vouchers.findById(voucherId)) { "voucher $voucherId vanished after its balance change" }
                return stored to true
            }
            missed = current.remainingValue
        }
        val number = vouchers.findById(voucherId)?.voucherNumber ?: voucherId.toString()
        throw IllegalStateException("voucher $number: balance changed concurrently $MAX_ATTEMPTS times")
    }

    private fun fullyRedeemedAt(
        current: VoucherRecord,
        remaining: Decimal,
    ): LocalDateTime? = if (remaining.compareTo(Decimal.ZERO) == 0 && current.fullyRedeemedAt == null) now() else current.fullyRedeemedAt

    /** SQLState 40001 and "could not serialize": what the engines raise themselves, so every retry layer knows it. */
    private fun invisibleChange(current: VoucherRecord) =
        SQLException(
            "could not serialize the balance change of voucher ${current.voucherNumber}: its balance changed " +
                "concurrently and this transaction's snapshot cannot see the change",
            SERIALIZATION_FAILURE,
        )

    private companion object {
        const val MAX_ATTEMPTS = 10
        const val SERIALIZATION_FAILURE = "40001"
    }
}
