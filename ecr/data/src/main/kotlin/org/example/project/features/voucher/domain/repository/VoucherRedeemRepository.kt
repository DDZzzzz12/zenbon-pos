package org.example.project.features.voucher.domain.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.features.voucher.domain.models.NewVoucherRedeem
import org.example.project.features.voucher.domain.models.VoucherRedeemRecord
import org.example.project.features.voucher.domain.models.VoucherRedemptionHistoryRow
import org.example.project.features.voucher.domain.models.VoucherRedemptionRow

/** The `voucher_redeem` table, read with its payment's bill. Non-suspend; never opens a transaction. */
interface VoucherRedeemRepository {
    /** Every redemption of voucher [voucherId], newest first (ties: newest id first). */
    fun history(voucherId: Long): List<VoucherRedemptionHistoryRow>

    /** Redemptions made in `[start, end]` (both inclusive), ordered by redemption time, then id. */
    fun redeemedBetween(
        start: LocalDateTime,
        end: LocalDateTime,
    ): List<VoucherRedemptionRow>

    /** Inserts [redeem], stamped now, and returns it as stored. */
    fun create(redeem: NewVoucherRedeem): VoucherRedeemRecord

    /**
     * The redemption of each of [paymentIds] that has one, keyed by payment id (a payment carries at most
     * one; were there several, the lowest id). An empty collection runs no query.
     */
    fun byPaymentIds(paymentIds: Collection<Long>): Map<Long, VoucherRedeemRecord>

    /**
     * Every redemption of each of [paymentIds], by id within a payment; a payment without one has no key. For a reader
     * that must see a payment carrying several (the DSFinV-K export follows the entity back-reference, which resolves
     * such a payment to none). Any number of ids (the read is chunked); an empty collection runs no query.
     */
    fun allByPaymentIds(paymentIds: Collection<Long>): Map<Long, List<VoucherRedeemRecord>>

    /** Stamps exactly the redemptions [ids] as reversed by Storno bill [reversedByBillId]; returns the rows changed. */
    fun markReversed(
        ids: Collection<Long>,
        reversedByBillId: Long,
    ): Int

    /**
     * The ids of the standing redemptions (not reversed by a Storno) in no Z-Bon yet, redeemed strictly between [start]
     * and [end] (both exclusive); ascending. A reversed redemption never matches, so it stays in no Z-Bon.
     */
    fun standingUnclosedIdsIn(
        start: LocalDateTime,
        end: LocalDateTime,
    ): List<Long>

    /** Sets `zbon_id` of exactly the redemptions [ids] to [zBonId] and nothing else; returns the rows changed (repeated ids count once). */
    fun stampZBon(
        ids: Collection<Long>,
        zBonId: Long,
    ): Int

    /** The redemptions of Z-Bon [zBonId], by id. */
    fun byZBon(zBonId: Long): List<VoucherRedeemRecord>

    /**
     * The redemptions each Storno bill among [billIds] reversed (`reversed_by_bill_id`), by id; every requested id is a
     * key, a bill that reversed none maps to an empty list. Any number of ids (the read is chunked); an empty collection
     * runs no query.
     */
    fun reversedByBills(billIds: Collection<Long>): Map<Long, List<VoucherRedeemRecord>>
}
