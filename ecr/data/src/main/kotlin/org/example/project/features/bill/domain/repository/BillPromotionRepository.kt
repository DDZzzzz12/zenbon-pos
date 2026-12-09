package org.example.project.features.bill.domain.repository

import org.example.project.features.bill.domain.models.BillPromotionRecord
import org.example.project.features.bill.domain.models.ClosingPromotionRow
import org.example.project.features.bill.domain.models.NewBillPromotion
import org.example.project.money.Decimal

/**
 * The promotions applied to bills (`bill_promotion`) over a [org.example.project.db.DatabaseEngine], each with its
 * promotion's name. Rows come by id. Never opens a transaction (the calling service owns it).
 */
interface BillPromotionRepository {
    /** The promotions applied to bill [billId], by id. */
    fun byBill(billId: Long): List<BillPromotionRecord>

    /** The promotions of every bill in [ids], by id; every requested id is a key, a bill without any maps to an empty list. */
    fun byBills(ids: Collection<Long>): Map<Long, List<BillPromotionRecord>>

    /**
     * The promotions the Z-Bon closing [zBonId] counts, by `bill_promotion` id: those on its bills that are not
     * training, not a cancelled original (`deleting_reason`) and not a Storno (`deleted_bill_id`). One row per
     * applied promotion; nothing is summed here, the caller reduces the amounts.
     */
    fun ofClosing(zBonId: Long): List<ClosingPromotionRow>

    /** Inserts [p] on the caller's write transaction and returns its id. */
    fun insert(p: NewBillPromotion): Long

    /** Rewrites applied promotion [id]'s deduction to [amount]; false when there is no such row. */
    fun setDeducted(
        id: Long,
        amount: Decimal,
    ): Boolean
}
