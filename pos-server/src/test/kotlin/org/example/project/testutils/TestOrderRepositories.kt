package org.example.project.testutils

import org.example.project.features.order.data.repository.CancellationRepositoryImpl
import org.example.project.features.order.data.repository.ItemTransferRepositoryImpl
import org.example.project.features.order.data.repository.OrderItemRepositoryImpl
import org.example.project.features.order.data.repository.OrderRepositoryImpl

/** The four order repositories over the engine, as the server wires them ([testOrderRepositories]). */
data class TestOrderRepositories(
    val orders: OrderRepositoryImpl,
    val orderItems: OrderItemRepositoryImpl,
    val cancellations: CancellationRepositoryImpl,
    val itemTransfers: ItemTransferRepositoryImpl,
)
