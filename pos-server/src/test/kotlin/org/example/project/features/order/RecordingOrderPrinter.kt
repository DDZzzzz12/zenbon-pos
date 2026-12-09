package org.example.project.features.order

import org.example.project.core.domain.dto.order.OrderDto
import org.example.project.core.domain.dto.printer.PrinterDto
import org.example.project.core.domain.enums.setup.Language
import org.example.project.features.printer.domain.service.PrinterService
import java.util.Collections

/** A [PrinterService] that records the kitchen tickets ([printOrder]) instead of printing them; the rest goes to [real]. */
class RecordingOrderPrinter(
    private val real: PrinterService,
) : PrinterService by real {
    /** One printed ticket: the order as sent and the printer it went to. */
    data class Ticket(
        val order: OrderDto.OrderResponseDto,
        val printerId: Long?,
    )

    val tickets: MutableList<Ticket> = Collections.synchronizedList(mutableListOf())

    override suspend fun printOrder(
        order: OrderDto.OrderResponseDto,
        printerId: Long?,
        language: Language?,
        takeAway: Boolean,
    ): PrinterDto.PrintResponseDto {
        tickets += Ticket(order, printerId)
        return PrinterDto.PrintResponseDto(success = true, message = "recorded", timestamp = "")
    }
}
