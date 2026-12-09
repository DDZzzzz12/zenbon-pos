package org.example.project.features.payment.domain.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.features.bill.domain.models.NewPayment
import org.example.project.features.payment.domain.models.PaymentRecord

/**
 * Bill payments (`payment`) over a [org.example.project.db.DatabaseEngine], each with its payment type's names and
 * flags. Rows come by id. Never opens a transaction (the calling service owns it).
 */
interface PaymentRepository {
    /** The payments recorded on bill [billId], by id. */
    fun byBill(billId: Long): List<PaymentRecord>

    /** The payments of every bill in [ids], by id; every requested id is a key, a bill without payments maps to an empty list. */
    fun byBills(ids: Collection<Long>): Map<Long, List<PaymentRecord>>

    /**
     * The payments refunded by each Storno Beleg in [billIds] (`refunded_bill_id`), by id; every requested id is a
     * key, a bill that refunded nothing maps to an empty list.
     */
    fun refundsOf(billIds: Collection<Long>): Map<Long, List<PaymentRecord>>

    /**
     * The bill of each of [paymentIds], keyed by payment id; an unknown id has no key. Any number of ids (the read is
     * chunked); an empty collection runs no query.
     */
    fun billIdsOf(paymentIds: Collection<Long>): Map<Long, Long>

    /** Inserts [p] on the caller's write transaction and returns its id. */
    fun insert(p: NewPayment): Long

    /**
     * Refunds the payments [ids] for Storno Beleg [reverseBillId]: REFUNDED, refunded at [at]. Only the named rows
     * change; returns how many did.
     */
    fun refund(
        ids: Collection<Long>,
        reverseBillId: Long,
        at: LocalDateTime,
    ): Int
}
