package org.example.project.features.order.mapper

import org.example.project.core.domain.dto.order.OrderDto
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.order.domain.models.OrderRecord
import org.example.project.features.order.domain.repository.OrderItemRepository
import org.example.project.features.tse.domain.repository.TseTransactionReader
import org.example.project.utils.builder.tse.toTseQrCodeContent

/**
 * Builds order responses from records in batched reads: the orders' lines (one `byOrders`, so a line moved to
 * another table stays on the order it was placed on), their options (one `extrasOf`) and the employee numbers
 * (one `employeeNumbersByIds`), and each signed order's TSE transaction through fiscal's [TseTransactionReader].
 * Runs inside the caller's transaction.
 */
class OrderResponses(
    private val orderItems: OrderItemRepository,
    private val employees: EmployeeRepository,
    private val tse: TseTransactionReader,
) {
    /** [orders] as responses, in their order; with [withTseData] each signed order carries its TSE QR content. */
    fun toResponses(
        orders: List<OrderRecord>,
        withTseData: Boolean,
    ): List<OrderDto.OrderResponseDto> {
        if (orders.isEmpty()) return emptyList()
        val lines = orderItems.byOrders(orders.map { it.id })
        val extras = orderItems.extrasOf(lines.map { it.id })
        val linesByOrder = lines.groupBy { it.orderId }
        val numbers = employees.employeeNumbersByIds(orders.map { it.employeeId }.distinct())
        return orders.map { order ->
            order.toOrderResponseDto(
                employeeNumber =
                    checkNotNull(numbers[order.employeeId]) {
                        "order ${order.id} was placed by missing employee ${order.employeeId}"
                    },
                items = linesByOrder[order.id].orEmpty().map { it.toLineView(extras[it.id].orEmpty()) },
                tseQr = if (withTseData) order.tseTransactionId?.let(::tseQrContent) else null,
            )
        }
    }

    /** The QR content of TSE transaction [id], read as a record on the caller's transaction. */
    private fun tseQrContent(id: Long): String? = tse.findById(id)?.toTseQrCodeContent()
}
