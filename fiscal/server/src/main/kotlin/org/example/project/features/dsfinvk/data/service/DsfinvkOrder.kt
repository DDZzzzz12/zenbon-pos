package org.example.project.features.dsfinvk.data.service

import org.example.project.features.order.domain.models.OrderItemRecord
import org.example.project.features.order.domain.models.OrderRecord

/** One order as the DSFinV-K order producers read it: the [order] and its [items] in id order (its POS_ZEILE order). */
data class DsfinvkOrder(
    val order: OrderRecord,
    val items: List<OrderItemRecord>,
) {
    companion object {
        /** The period's orders, in the period's order (id order). */
        fun of(period: DsfinvkPeriod): List<DsfinvkOrder> = period.orders.map { order -> DsfinvkOrder(order, period.itemsByOrder[order.id].orEmpty()) }
    }
}
