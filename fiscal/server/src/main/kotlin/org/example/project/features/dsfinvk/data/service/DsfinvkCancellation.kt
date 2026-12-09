package org.example.project.features.dsfinvk.data.service

import org.example.project.features.order.domain.models.CancellationRecord
import org.example.project.features.order.domain.models.OrderItemRecord
import org.example.project.features.order.domain.models.OrderRecord

/**
 * One cancellation row as the DSFinV-K cancellation producers read it: the [cancellation], the order line it cancels
 * ([item]) and that line's order ([order], null for an order-less line attached straight to the session).
 */
data class DsfinvkCancellation(
    val cancellation: CancellationRecord,
    val item: OrderItemRecord,
    val order: OrderRecord?,
) {
    companion object {
        /**
         * The period's cancellations, in the period's order (id order). The period loads the cancelled line of every
         * cancellation and the order of every line it holds, so a missing one is a row written after the period was
         * read: refuse with the rows named rather than export the cancellation without it.
         */
        fun of(period: DsfinvkPeriod): List<DsfinvkCancellation> =
            period.cancellations.map { cancellation ->
                val item =
                    period.itemsById[cancellation.orderItemId]
                        ?: error(
                            "DSFinV-K export: order line ${cancellation.orderItemId} of cancellation ${cancellation.id} not loaded with the period",
                        )
                DsfinvkCancellation(
                    cancellation = cancellation,
                    item = item,
                    order =
                        item.orderId?.let { id ->
                            period.ordersById[id]
                                ?: error("DSFinV-K export: order $id of order line ${item.id} not loaded with the period")
                        },
                )
            }
    }
}
