package org.example.project.features.order.domain.models

import org.example.project.core.domain.dto.order.OrderDto
import org.example.project.core.domain.enums.setup.Language

/** One kitchen or bar ticket of a created order: the lines one printer location prints, the printer and its language. */
data class OrderPrintJob(
    val orderDto: OrderDto.OrderResponseDto,
    val printerId: Long,
    val language: Language,
)
