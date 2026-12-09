package org.example.project.features.dsfinvk.data.service

import org.example.project.export.dsfinvk.builder.BonIdNamespace
import org.example.project.features.order.domain.models.OrderItemRecord
import org.example.project.features.order.domain.models.OrderRecord
import org.example.project.features.terminal.domain.models.TerminalRecord
import org.example.project.features.tse.domain.models.TseTransactionRecord

/**
 * One export's memo of the terminal each order's items were entered on, so every line of the same
 * order — order, bill, storno, cancellation — names the same till ([DsfinvkTerminalAttribution.entryTerminalOf]).
 *
 * Reads the orders, their TSE transactions and their terminals from the export's period ([of]), which holds the order
 * of every line it loaded, so a closing's ~1000 lines cost no query at all. The exported orders are resolved up front;
 * an order outside that set (an item billed in this window but ordered earlier) is resolved once on first use and then
 * memoised. An order, transaction or terminal the period lacks was written after the period was read: refused with the
 * rows named, never attributed by guess.
 */
class OrderLineTerminals(
    seed: Collection<OrderRecord>,
    private val ordersById: Map<Long, OrderRecord>,
    private val tseTransactions: Map<Long, TseTransactionRecord>,
    private val terminals: Map<Long, TerminalRecord>,
) {
    private val codeByOrderId = HashMap<Long, String?>()

    init {
        seed.forEach { codeByOrderId[it.id] = resolve(it) }
    }

    /**
     * The candidate POS_TERMINAL_ID of a line recording [item], resolved in this order: the order's
     * signing client, the order's recorded terminal, and — only for an item that has no order at
     * all — [orderlessFallback], the attributed TERMINAL_ID of the line's own Bon (the bill or
     * cancellation that carries it). An orderless item was entered at the till that settled it, so
     * its own Bon's signature names that till; an item WITH an order never falls back to the Bon,
     * even when the order is unattributable.
     */
    fun of(
        item: OrderItemRecord,
        orderlessFallback: String? = null,
    ): String? {
        val orderId = item.orderId ?: return orderlessFallback
        return codeByOrderId.getOrPut(orderId) {
            resolve(ordersById[orderId] ?: error("DSFinV-K export: order $orderId of order line ${item.id} not loaded with the period"))
        }
    }

    private fun resolve(order: OrderRecord): String? =
        DsfinvkTerminalAttribution.entryTerminalOf(
            DsfinvkTerminalAttribution.Vorgang(
                bonId = BonIdNamespace.order(order.id),
                signingClientId = DsfinvkTerminalAttribution.signingClientOf(transactionOf(order)),
                recordedTerminalCode = terminalCodeOf(order),
            ),
        )

    private fun transactionOf(order: OrderRecord): TseTransactionRecord? =
        order.tseTransactionId?.let { id ->
            tseTransactions[id] ?: error("DSFinV-K export: TSE transaction $id of order ${order.id} not loaded with the period")
        }

    private fun terminalCodeOf(order: OrderRecord): String? =
        order.terminalId?.let { id ->
            terminals[id]?.clientId ?: error("DSFinV-K export: terminal $id of order ${order.id} not loaded with the period")
        }

    companion object {
        /** The export's memo over [period]: its orders resolved up front, every other order of its lines on first use. */
        fun of(period: DsfinvkPeriod): OrderLineTerminals =
            OrderLineTerminals(
                seed = period.orders,
                ordersById = period.ordersById,
                tseTransactions = period.tseTransactions,
                terminals = period.terminals,
            )
    }
}
