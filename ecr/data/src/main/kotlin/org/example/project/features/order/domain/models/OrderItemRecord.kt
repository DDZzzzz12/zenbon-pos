package org.example.project.features.order.domain.models

import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.product.ProductType
import org.example.project.money.Decimal

/**
 * A `t_order_item` row as the repository returns it, with its product's number, names and type and its VAT
 * class and rate (joined). [orderId] is null on a counter voucher line, which hangs off the session alone;
 * [vatId] is the `vat` row's key, [vatRate] a fraction (0.19). Money is at the column scale (4), [discount]
 * the charged fraction at scale 2 (`0.85` = 15 % off).
 */
data class OrderItemRecord(
    val id: Long,
    val orderId: Long?,
    val sessionId: Long,
    val billId: Long?,
    val productId: Long,
    val productNumber: String,
    val productName: String,
    val productEnName: String?,
    val productChName: String?,
    val productType: ProductType,
    val unitPrice: Decimal,
    val finalPrice: Decimal,
    val itemStatus: ItemStatus,
    val vatId: String,
    val vatClass: String,
    val vatRate: Decimal,
    val discount: Decimal,
    val customPrice: Boolean,
    val takeAway: Boolean,
    val transferred: Boolean,
    val sideNotes: String?,
    /** The bill a Storno handed this line back from for re-billing; null on an ordered line. */
    val duplicatedFromBillId: Long?,
)
