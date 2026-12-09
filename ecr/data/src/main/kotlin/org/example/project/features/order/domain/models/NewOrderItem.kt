package org.example.project.features.order.domain.models

import org.example.project.money.Decimal

/**
 * A `t_order_item` row to insert: an OPEN line on session [sessionId], of order [orderId] (null for
 * a counter voucher line, which has no order). [vatId] is the `vat` row's key; [discount] is the charged fraction
 * (`0.85` = 15 % off). The money is written at the column scale (4), the discount at 2.
 */
data class NewOrderItem(
    val orderId: Long?,
    val sessionId: Long,
    val productId: Long,
    val unitPrice: Decimal,
    val finalPrice: Decimal,
    val vatId: String,
    val discount: Decimal,
    val customPrice: Boolean,
    val takeAway: Boolean,
    val sideNotes: String?,
    /** The bill a Storno's re-billable copy was duplicated from; null on every other line. */
    val duplicatedFromBillId: Long? = null,
    /** A Storno's copy keeps its original's flag; every other line starts not transferred. */
    val transferred: Boolean = false,
)
