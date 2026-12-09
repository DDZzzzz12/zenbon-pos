package org.example.project.features.order.mapper

import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.product.ProductType
import java.math.BigDecimal

/**
 * What the order-line DTOs ([toGroupedOrderItemResponseDto], [toOrderItemResponseDto]) read of one order line,
 * whichever source it comes from: an `OrderItem` entity or an `OrderItemRecord` with its options. Money is
 * held at the scale the source gives, because the grouping compares it with [BigDecimal.equals]. [vatId] is
 * the `vat` row's key (the DTO's `vatClass`), [vatClass] its class name (part of the grouping key).
 */
data class OrderLineView(
    val id: Long,
    val orderId: Long?,
    val productId: Long,
    val productNumber: String,
    val productName: String,
    val productEnName: String?,
    val productChName: String?,
    val productType: ProductType,
    val unitPrice: BigDecimal,
    val finalPrice: BigDecimal,
    val itemStatus: ItemStatus,
    val vatId: String,
    val vatClass: String,
    val vatRate: BigDecimal,
    val discount: BigDecimal,
    val customPrice: Boolean,
    val takeAway: Boolean,
    val transferred: Boolean,
    val sideNotes: String?,
    val extras: List<OrderLineExtraView>,
)
