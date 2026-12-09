package org.example.project.features.voucher.domain.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.voucher.VoucherDto
import org.example.project.core.domain.enums.voucher.VoucherInvalidationSource
import org.example.project.features.voucher.domain.models.NewVoucher
import org.example.project.features.voucher.domain.models.VoucherRecord
import org.example.project.money.Decimal

/**
 * The `voucher` table. Non-suspend and never opens a transaction: the calling service owns it. Every read
 * returns [VoucherRecord] with the issuing employee's id; lists are ordered and paged by id.
 */
interface VoucherRepository {
    /** The voucher numbered exactly [voucherNumber], or null. */
    fun findByNumber(voucherNumber: String): VoucherRecord?

    /** Vouchers still ACTIVE, not fully redeemed and with a non-zero balance; `limit` null = all. */
    fun active(
        limit: Int?,
        offset: Int,
    ): List<VoucherRecord>

    /** Vouchers whose number contains [term], case-insensitively; `limit` null = all. */
    fun searchByNumber(
        term: String,
        limit: Int?,
        offset: Int,
    ): List<VoucherRecord>

    /** Vouchers created in `[start, end]` (both inclusive), ordered by creation time, then id. */
    fun createdBetween(
        start: LocalDateTime,
        end: LocalDateTime,
    ): List<VoucherRecord>

    /**
     * Counts and value totals over every voucher, summed exactly. "Active" and the remaining value share one
     * predicate (ACTIVE and not fully redeemed); redeemed = issued − remaining − invalidated.
     */
    fun statistics(): VoucherDto.VoucherStatistics

    /** The voucher with [id], or null. */
    fun findById(id: Long): VoucherRecord?

    /** The remaining value of each voucher among [ids] that exists, keyed by id. An empty [ids] runs no query. */
    fun remainingValuesOf(ids: Collection<Long>): Map<Long, Decimal>

    /**
     * Inserts [voucher] with its full value remaining, stamped now, and returns it as stored (re-read by
     * number). A taken number fails on the unique index.
     */
    fun create(voucher: NewVoucher): VoucherRecord

    /** Vouchers created in `[from, until)`: [from] inclusive, [until] exclusive. Feeds the next voucher number. */
    fun countCreatedBetween(
        from: LocalDateTime,
        until: LocalDateTime,
    ): Long

    /**
     * Sets the balance of voucher [id] to [remaining] and its `fully_redeemed_at` to [fullyRedeemedAt], but
     * only while the stored balance still equals [expected]. True iff exactly one row changed; false when
     * the balance moved since it was read, or there is no such voucher. The caller computes [remaining].
     */
    fun compareAndSetBalance(
        id: Long,
        expected: Decimal,
        remaining: Decimal,
        fullyRedeemedAt: LocalDateTime?,
    ): Boolean

    /**
     * Invalidates voucher [id] while it is still unused, in one conditional `UPDATE`: only while it is
     * ACTIVE and its balance equals its original value, so a concurrent debit and this guard cannot be
     * separated. Writes status INVALIDATED, [reason], [source], `invalidated_at` = now and a balance of
     * `0.00`. True iff the row changed; false for a (partly) spent, already invalidated or unknown voucher.
     */
    fun invalidateIfUnused(
        id: Long,
        reason: String,
        source: VoucherInvalidationSource,
    ): Boolean

    /**
     * The voucher of each of [orderItemIds] that has one, keyed by order-item id; an item with several
     * gets its lowest-id voucher. Unknown ids are left out; an empty collection runs no query.
     */
    fun byOrderItemIds(orderItemIds: Collection<Long>): Map<Long, VoucherRecord>

    /** Points voucher [id] at order item [orderItemId]. True iff the voucher exists. */
    fun relinkOrderItem(
        id: Long,
        orderItemId: Long,
    ): Boolean

    /** The ids of the vouchers in no Z-Bon yet created strictly between [start] and [end] (both exclusive); ascending. */
    fun unclosedIdsCreatedIn(
        start: LocalDateTime,
        end: LocalDateTime,
    ): List<Long>

    /** Sets `zbon_id` of exactly the vouchers [ids] to [zBonId] and nothing else; returns the rows changed (repeated ids count once). */
    fun stampZBon(
        ids: Collection<Long>,
        zBonId: Long,
    ): Int

    /** The vouchers of Z-Bon [zBonId], by id. */
    fun byZBon(zBonId: Long): List<VoucherRecord>
}
