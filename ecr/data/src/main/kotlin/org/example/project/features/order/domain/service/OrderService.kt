/**
 * Service interface for order business logic operations.
 *
 * Defines the contract for order business operations including order management,
 * validation, and coordination with repository layer.
 *
 * Errors are surfaced by throwing [org.example.project.infrastructure.errors.PosException];
 * the global StatusPages handler converts them to RFC 7807 problem+json responses.
 *
 * @since 1.0.0
 * @author Generated with Claude Code
 */
package org.example.project.features.order.domain.service

import org.example.project.core.domain.dto.order.OrderDto
import org.example.project.core.domain.enums.auth.Capability
import org.example.project.features.order.domain.models.OrderCreateCall
import org.example.project.features.order.domain.models.OrderCreateSettings
import org.example.project.features.order.domain.models.PreparedOrder

interface OrderService {
    /**
     * Retrieves the orders of a table session, by id, each with its lines (also those since moved to another
     * table) and the TSE QR content of a signed order.
     */
    suspend fun getOrdersByTableSessionId(tableSessionId: Long): List<OrderDto.OrderResponseDto>

    /**
     * Creates a new order with business rule validation, TSE signing, and printing: [prepareSettings], then
     * [createInTransaction] in one REPEATABLE_READ write transaction (retried on a serialization failure), then
     * [completeCreated] after the commit. Audited as `CREATE_ORDER`.
     *
     * @param actorCapabilities What the acting principal holds **for this request**, exactly as the
     *   route-authorization plugin resolved it (`call.heldCapabilities()`): the permission group,
     *   narrowed by the station mask, plus whatever an active manager step-up lends. The steep-discount
     *   and custom-price checks read this set. They used to re-resolve the employee's GROUP on their
     *   own, a second opinion that could not see a step-up — so a manager's PIN unlocked the till's
     *   discount panel and `/me`, and the server then refused the same 25 % with 403 (R5-1). There is
     *   deliberately no default: a caller must say what the actor holds, not have it guessed.
     *
     * A line carrying any discount or a custom price is refused with 403 when the order is registered
     * under the order station's shared account ([employeeId] is the `TERMINAL_DEVICE` employee — a
     * station JWT or a bare station device token), unless `PriceAuthority.mayPriceLinesAs` allows it:
     * pricing is not done under the station account at all (finding E-2), and no capability or
     * step-up changes that. A person's own login prices as that person on any device (owner's
     * decision 2026-09-28: attribution, not device).
     *
     * @param allowVoucherProduct A line for a `ProductType.VOUCHER` product is refused with 400
     *   `VOUCHER_PRODUCT_NOT_ORDERABLE` unless this is true. Only the voucher service's table-session
     *   sale passes true: it creates the voucher record that gives the line its value. Ordered
     *   directly, the `VOU` product books a 0,00 sale with no voucher behind it (QA MD-10).
     */
    suspend fun createOrder(
        request: OrderDto.CreateOrderRequestDto,
        employeeId: String,
        deviceId: String,
        actorCapabilities: Set<Capability>,
        allowVoucherProduct: Boolean = false,
    ): OrderDto.OrderResponseDto

    /**
     * The shop settings an order create reads before its transaction (TSE mode, VAT mapping, printing, round-robin
     * assignment), and the order-number counter seeded (`OrderNumberAllocator.ensureSeeded`, its own transaction).
     * Call once per attempt, before the transaction [createInTransaction] runs on opens.
     */
    suspend fun prepareSettings(): OrderCreateSettings

    /**
     * Writes the order [call] asks for on the caller's write transaction (REPEATABLE_READ), with [settings] from
     * [prepareSettings]; opens no transaction and does nothing outside the database. Checks and refusals are
     * [createOrder]'s, in its order. Returns the response, the AVBestellung to sign, the kitchen tickets and the
     * table card, all built from the values written, for [completeCreated] once the transaction committed.
     *
     * Lock order: the `r_table` row, the rotation lock and its cursor (1003, 1004) when the order opens the table,
     * then the `table_session` row.
     */
    fun createInTransaction(
        call: OrderCreateCall,
        settings: OrderCreateSettings,
    ): PreparedOrder

    /**
     * What follows the commit of [prepared]: the table card, the rotation's new "next" when the order ran the pick,
     * the TSE signing of the AVBestellung and its outcome on the order (both run to completion even when the caller
     * is cancelled meanwhile; the cancellation is rethrown afterwards), then the kitchen tickets, detached. In FAIL
     * mode the committed order is CANCELLED and 503 `TSE_SIGNING_FAILED` thrown — attached as suppressed to the
     * caller's cancellation when the caller was cancelled. Returns the response.
     */
    suspend fun completeCreated(prepared: PreparedOrder): OrderDto.OrderResponseDto

    /**
     * Prints a reference receipt (Referenzdruck) for a table's current order items.
     */
    suspend fun referencePrint(
        tableId: Long,
        orderItemIds: List<Long>,
        employeeId: String,
    )
}
