package org.example.project.features.dsfinvk.data.service

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.tse.TseEntityType
import org.example.project.features.bill.domain.models.BillPromotionRecord
import org.example.project.features.bill.domain.models.BillRecord
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.kassenbuch.domain.models.KassenbuchHeaderRecord
import org.example.project.features.order.domain.models.CancellationRecord
import org.example.project.features.order.domain.models.OrderItemRecord
import org.example.project.features.order.domain.models.OrderRecord
import org.example.project.features.payment.domain.models.PaymentRecord
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.features.setup.domain.models.ShopInfoRecord
import org.example.project.features.terminal.domain.models.TerminalRecord
import org.example.project.features.tse.domain.models.TseTransactionRecord
import org.example.project.features.voucher.domain.models.VoucherRedeemRecord
import org.example.project.features.zBon.domain.models.ZBonRecord
import java.util.UUID

/**
 * Loads the [DsfinvkPeriod] of a DSFinV-K export through [sources], in the caller's transaction (non-suspend; no lock,
 * no write). The selections are the export's own predicates; every read is id-ordered and chunked by its repository.
 */
class DsfinvkPeriodReader(
    private val sources: DsfinvkSources,
) {
    /** The closings an export of [start] (inclusive) to [endExclusive] (exclusive) covers, by `zbon_nummer` then id. */
    fun closingsOnly(
        start: LocalDateTime,
        endExclusive: LocalDateTime,
    ): List<ZBonRecord> = sources.zBons.createdIn(start, endExclusive)

    /**
     * The period of exactly [zBons] (non-empty, in `zbon_nummer` then id order, as [closingsOnly] returns them): their
     * Vorgänge and everything those reach. Expects a shop: the caller refuses an export without one first. A caller
     * breaking either precondition is a defect (`check`, a 500), never a bad request.
     */
    fun load(zBons: List<ZBonRecord>): DsfinvkPeriod {
        check(zBons.isNotEmpty()) { "a period covers at least one closing" }
        check(zBons.zipWithNext().all { (a, b) -> a.zbonNummer < b.zbonNummer || (a.zbonNummer == b.zbonNummer && a.id < b.id) }) {
            "the closings of a period are in zbon_nummer then id order: ${zBons.map { it.zbonNummer to it.id }}"
        }
        val shop = checkNotNull(sources.shops.first()) { "No shop info found" }
        val selection = select(zBons)
        val graph = BillGraph.load(sources, selection.bills)
        val items = loadItems(selection, graph)
        return assemble(
            Header(shop, sources.config.getSettingAsString(shop.shopId, ConfigKey.KASSEN_MELDUNG_CONFIG.key), zBons),
            selection,
            graph,
            items,
        )
    }

    /** The export's four Vorgang selections over [zBons]. */
    private fun select(zBons: List<ZBonRecord>): Selection {
        val zBonIds = zBons.map { it.id }
        val windowStart = zBons.minOf { it.startTime }
        val windowEnd = zBons.maxOf { it.endTime }
        val entries =
            sources.kassenbuch
                .exportCandidates(zBonIds, windowStart, windowEnd)
                .filter { entry -> linkedClosingFor(zBons, entry.zBonId, entry.createdAt) != null }
        val orders =
            (sources.orders.byZBons(zBonIds) + sources.orders.unlinkedBetween(windowStart, windowEnd))
                .distinctBy { it.id }
                .sortedBy { it.id }
                .filter { order -> linkedClosingFor(zBons, order.zBonId, order.orderTime) != null }
        return Selection(
            zBons = zBons,
            bills = sources.bills.byZBons(zBonIds),
            entries = entries,
            orders = orders,
            cancellations = sources.cancellations.byZBons(zBonIds),
        )
    }

    /** Every item the export navigates to, with the orders they belong to. */
    private fun loadItems(
        selection: Selection,
        graph: BillGraph,
    ): Items {
        val byOrder = sources.orderItems.byOrders(selection.orders.map { it.id }).groupBy { it.orderId!! }
        val known = (graph.items + byOrder.values.flatten()).associateBy { it.id }
        val promotedIds =
            graph.promotions.values
                .flatten()
                .mapNotNull { it.orderItemId }
        val missing = (selection.cancellations.map { it.orderItemId } + promotedIds).filterNot { it in known }.distinct()
        val byId = (known.values + sources.orderItems.findByIds(missing)).associateBy { it.id }.toSortedMap()
        val selectedOrderIds = selection.orders.mapTo(HashSet()) { it.id }
        val orderIds =
            byId.values
                .mapNotNull { it.orderId }
                .distinct()
                .filterNot { it in selectedOrderIds }
        val ordersById = (selection.orders + sources.orders.byIds(orderIds)).associateBy { it.id }.toSortedMap()
        return Items(byOrder, byId, ordersById)
    }

    private fun assemble(
        header: Header,
        selection: Selection,
        graph: BillGraph,
        items: Items,
    ): DsfinvkPeriod {
        val itemIds = items.byId.keys
        val extras = sources.orderItems.extrasOf(itemIds)
        val sessions = sessionsOf(graph.bills.values, items)
        val books =
            sources.books.findByIds(selection.entries.flatMap { listOfNotNull(it.cashBookId, it.counterpartyBookId) }.distinct())
        val exported = exportedOf(selection, books.mapValues { it.value.isFiscal })
        val superseded = Superseded.load(sources, exported)
        val headers = headersOf(selection.entries)
        return DsfinvkPeriod(
            shop = header.shop,
            kassenConfigJson = header.kassenConfigJson,
            zBons = header.zBons,
            bills = selection.bills,
            kassenbuchEntries = selection.entries,
            kassenbuchHeadersById = headers,
            kassenbuchLines = sources.kassenbuch.linesOf(selection.entries.map { it.id }),
            orders = selection.orders,
            cancellations = selection.cancellations,
            billsById = graph.bills,
            zBonsById = closingsOf(header.zBons, graph, items, selection.cancellations.mapNotNull { it.zBonId } + headers.values.mapNotNull { it.zBonId }),
            clearingOriginals = graph.clearingOriginals,
            itemsByBill = graph.items.groupBy { it.billId!! },
            itemsByOrder = items.byOrder,
            itemsById = items.byId,
            extrasByItem = extras,
            cancellationsByItem = sources.cancellations.byOrderItemIds(itemIds),
            vouchersByItem = sources.vouchers.byOrderItemIds(itemIds),
            products =
                sources.products.findByIds(
                    items.byId.values
                        .map { it.productId }
                        .distinct(),
                ),
            productExtras =
                sources.productExtras.findByIds(
                    extras.values
                        .flatten()
                        .mapNotNull { it.productExtrasId }
                        .distinct(),
                ),
            vats = sources.vats.findAll().associateBy { it.id },
            paymentTypes =
                sources.paymentTypes
                    .getAllPaymentTypes(includeInactive = true)
                    .associateBy { it.id }
                    .toSortedMap(),
            paymentsByBill = graph.payments,
            refundsByBill = graph.refunds,
            vatDetailsByBill = sources.vatDetails.byBills(graph.bills.keys),
            promotionsByBill = graph.promotions,
            promotions =
                sources.promotions.findByIds(
                    graph.promotions.values
                        .flatten()
                        .map { it.promotionId }
                        .distinct(),
                ),
            redemptionsByPayment = redemptionsOf(graph),
            reversedRedemptionsByBill = sources.redeems.reversedByBills(graph.bills.keys),
            sessions = sessions.associateBy { it.id },
            tables = sources.tables.byIds(sessions.map { it.tableId }.distinct()).associateBy { it.id },
            customers = sources.customers.findByIds(sessions.mapNotNull { it.customerId }.distinct()).associateBy { it.id },
            firstOrderTimeBySession =
                firstOrderTimeBySession(
                    graph.bills.values
                        .map { it.tableSessionId }
                        .distinct(),
                ),
            ordersById = items.ordersById,
            tseTransactions = tseTransactionsOf(graph, selection, items, superseded),
            terminals = terminalsOf((graph.bills.values.map { it.terminalId } + items.ordersById.values.map { it.terminalId })),
            employees = employeesOf(graph, selection, items),
            cashBooks = books,
            supersededLinked = superseded.linked,
            supersededByReference = superseded.byReference,
            lateSigningNotes = exported.references.mapValues { (kind, refs) -> sources.lateSigning.notesFor(kind, refs) },
            openStartedByReference =
                exported.references.mapValues { (kind, refs) ->
                    sources.tseTransactions
                        .startedByReference(listOf(kind.name), refs)
                        .filter { it.referenceId != null }
                        .groupBy { it.referenceId!! }
                        .mapValues { (_, rows) -> rows.maxBy { it.id } }
                },
        )
    }

    private fun sessionsOf(
        bills: Collection<BillRecord>,
        items: Items,
    ) = sources.sessions.byIds(
        (bills.map { it.tableSessionId } + items.ordersById.values.map { it.tableSessionId } + items.byId.values.map { it.sessionId })
            .distinct(),
    )

    /** The entries and, one hop, the originals they correct (the export never reads an original's own original). */
    private fun headersOf(entries: List<KassenbuchHeaderRecord>): Map<Long, KassenbuchHeaderRecord> {
        val own = entries.associateBy { it.id }
        val corrected = entries.mapNotNull { it.correctsHeaderId }.filterNot { it in own }.distinct()
        return (own + sources.kassenbuch.findHeaders(corrected)).toSortedMap()
    }

    /** Base's `Payment.voucherRedeem` back-reference: a payment's single redemption, none when it has several. */
    private fun redemptionsOf(graph: BillGraph): Map<Long, VoucherRedeemRecord> {
        val paymentIds = (graph.payments.values.flatten() + graph.refunds.values.flatten()).map { it.id }.distinct()
        return sources.redeems
            .allByPaymentIds(paymentIds)
            .mapNotNull { (paymentId, redemptions) -> redemptions.singleOrNull()?.let { paymentId to it } }
            .toMap()
    }

    private fun closingsOf(
        zBons: List<ZBonRecord>,
        graph: BillGraph,
        items: Items,
        /** The closings the cancellations, the entries and the corrected originals name. */
        alsoNamed: List<Long>,
    ): Map<Long, ZBonRecord> {
        val named =
            graph.bills.values.mapNotNull { it.zbonId } +
                items.ordersById.values.mapNotNull { it.zBonId } +
                alsoNamed
        val own = zBons.associateBy { it.id }
        return (own + sources.zBons.findByIds(named.filterNot { it in own }.distinct())).toSortedMap()
    }

    /** Base's `firstOrderTimeBySession`: the earliest order of each session, any order of it. */
    private fun firstOrderTimeBySession(sessionIds: List<Long>): Map<Long, LocalDateTime> =
        sources.orders
            .bySessions(sessionIds)
            .groupBy { it.tableSessionId }
            .mapValues { (_, orders) -> orders.minOf { it.orderTime } }

    private fun tseTransactionsOf(
        graph: BillGraph,
        selection: Selection,
        items: Items,
        superseded: Superseded,
    ): Map<Long, TseTransactionRecord> {
        val linked =
            graph.bills.values.mapNotNull { it.tseTransactionId } +
                items.ordersById.values.mapNotNull { it.tseTransactionId } +
                selection.cancellations.mapNotNull { it.tseTransactionId } +
                selection.entries.mapNotNull { it.tseTransactionId }
        val rows = sources.tse.findByIds(linked.distinct()) + superseded.all.associateBy { it.id }
        val replacements =
            superseded.all
                .mapNotNull { it.supersededById }
                .filterNot { it in rows }
                .distinct()
        return (rows + sources.tse.findByIds(replacements)).toSortedMap()
    }

    private fun terminalsOf(ids: List<Long?>): Map<Long, TerminalRecord> =
        ids
            .filterNotNull()
            .distinct()
            .sorted()
            .mapNotNull { sources.terminals.findById(it) }
            .associateBy { it.id }

    /** Memoised `getEmployeeById` per distinct id; there is no batch read of employees. */
    private fun employeesOf(
        graph: BillGraph,
        selection: Selection,
        items: Items,
    ): Map<UUID, EmployeeRecord> =
        (
            graph.bills.values.map { it.employeeId } +
                items.ordersById.values.map { it.employeeId } +
                selection.cancellations.map { it.employeeId } +
                selection.entries.map { it.employeeId }
        ).distinct()
            .mapNotNull { sources.employees.getEmployeeById(it) }
            .associateBy { it.id }

    /** What the export emits, per kind: exportable entries skip the Z-Bon aggregate and non-fiscal books. */
    private fun exportedOf(
        selection: Selection,
        fiscalBook: Map<Long, Boolean>,
    ): Exported {
        val entries = selection.entries.filter { isExportableKassenbuchEntry(it.isZbonAggregate, fiscalBook[it.cashBookId] == true) }
        val linked =
            selection.bills.mapNotNull { it.tseTransactionId } +
                entries.mapNotNull { it.tseTransactionId } +
                selection.orders.mapNotNull { it.tseTransactionId } +
                selection.cancellations.mapNotNull { it.tseTransactionId }
        return Exported(
            linkedTseIds = linked,
            references =
                linkedMapOf(
                    TseEntityType.BILL to selection.bills.map { it.id.toString() },
                    TseEntityType.KASSENBUCH to entries.map { it.id.toString() },
                    TseEntityType.ORDER to selection.orders.map { it.id.toString() },
                    TseEntityType.CANCELLATION to selection.cancellations.map(::cancellationBatchKey).distinct(),
                ),
        )
    }

    private fun cancellationBatchKey(cancellation: CancellationRecord): String =
        cancellationBatchKey(cancellation.batchId, cancellation.tseTransactionId, cancellation.id)

    internal companion object {
        /**
         * The export's batch key of a cancellation row, shared by this reader and the export's producers: the rows one
         * cancel action wrote ([batchId]); for a row written before `batch_id` existed, the TSE transaction it shares
         * with the other rows of its action ([tseTransactionId], those rows WERE one action, so they group into one
         * `C-tx<n>` Vorgang); for a legacy row with neither, the row itself ([id]), the standalone BON_ID it always had.
         */
        fun cancellationBatchKey(
            batchId: String?,
            tseTransactionId: Long?,
            id: Long,
        ): String = batchId ?: tseTransactionId?.let { "tx$it" } ?: id.toString()

        /**
         * The export's Kassenbuch rule, shared by this reader and the export's producers: an entry is exported unless it
         * is the Z-Bon's aggregate entry ([isZbonAggregate], bookkeeping over sales the bills already carry) or it was
         * booked in a non-fiscal cash book ([bookIsFiscal] false: a Tresor or Nebenkasse is outside § 146a AO).
         */
        fun isExportableKassenbuchEntry(
            isZbonAggregate: Boolean,
            bookIsFiscal: Boolean,
        ): Boolean = !isZbonAggregate && bookIsFiscal

        /**
         * The export's closing rule, shared by this reader's selections and the export's producers: the first of [zBons]
         * (in `zbon_nummer` order) whose inclusive window covers [at].
         */
        fun closingFor(
            zBons: List<ZBonRecord>,
            at: LocalDateTime,
        ): ZBonRecord? = zBons.find { at >= it.startTime && at <= it.endTime }

        /**
         * The export's attribution rule for a Vorgang that may record its closing (an order, a Kassenbuch entry),
         * shared by this reader's selections and the export's producers: the closing it is linked to ([linkedZBonId])
         * when that is one of [zBons], else ([linkedZBonId] null, a row written before the link existed) the closing
         * whose window covers [at] ([closingFor]).
         *
         * Round-3 INV-F8 / round-4 KABS-1: every producer of these Vorgänge resolves its closing here, so a Vorgang can
         * never land in one file's closing but a different file's, and never in two at once. The link is checked
         * FIRST, which is also what makes the export tolerate Kassenbuch rows whose `createdAt` was frozen by the
         * pre-KABS-1 column default: such an entry is selected by its link and still resolves to the right closing.
         *
         * Round-5: a LINKED Vorgang whose closing is absent from [zBons] resolves to null. It does NOT fall through to
         * the covering window: that would relabel the row with a foreign Z_NR, and since the export that does contain
         * its closing emits it too (under its true Z_NR), a day-by-day export set would carry the same Vorgang twice
         * under two different Kassenabschlüsse. Only an UNLINKED Vorgang is attributed by window.
         */
        fun linkedClosingFor(
            zBons: List<ZBonRecord>,
            linkedZBonId: Long?,
            at: LocalDateTime,
        ): ZBonRecord? = if (linkedZBonId == null) closingFor(zBons, at) else zBons.firstOrNull { it.id == linkedZBonId }
    }

    private class Header(
        val shop: ShopInfoRecord,
        val kassenConfigJson: String?,
        val zBons: List<ZBonRecord>,
    )

    private class Selection(
        val zBons: List<ZBonRecord>,
        val bills: List<BillRecord>,
        val entries: List<KassenbuchHeaderRecord>,
        val orders: List<OrderRecord>,
        val cancellations: List<CancellationRecord>,
    )

    private class Items(
        val byOrder: Map<Long, List<OrderItemRecord>>,
        val byId: Map<Long, OrderItemRecord>,
        val ordersById: Map<Long, OrderRecord>,
    )

    private class Exported(
        val linkedTseIds: List<Long>,
        val references: Map<TseEntityType, List<String>>,
    )

    /** Base's two routes to the superseded rows of the exported Vorgänge (`supersededTransactionsForExport`). */
    private class Superseded(
        val linked: List<TseTransactionRecord>,
        val byReference: Map<TseEntityType, List<TseTransactionRecord>>,
    ) {
        val all: List<TseTransactionRecord> get() = (linked + byReference.values.flatten()).distinctBy { it.id }

        companion object {
            fun load(
                sources: DsfinvkSources,
                exported: Exported,
            ) = Superseded(
                linked = sources.tseTransactions.supersededLinkedTo(exported.linkedTseIds.distinct()),
                byReference =
                    exported.references.mapValues { (kind, refs) ->
                        sources.tseTransactions.supersededByReference(listOf(kind.name), refs)
                    },
            )
        }
    }

    /**
     * The exported bills and every original behind them, followed until closed: a Storno's original
     * (`deleted_bill_id`), a Neubuchung's (`rebooks_bill_id`), a re-bill's item sources (`duplicated_from_bill_id`) and
     * a till clearing's original (accounting port; asked for exported bills only, as the export does). Their items,
     * payments, refunds and promotions are loaded with them.
     */
    private class BillGraph(
        val bills: Map<Long, BillRecord>,
        val items: List<OrderItemRecord>,
        val clearingOriginals: Map<Long, Long>,
        val payments: Map<Long, List<PaymentRecord>>,
        val refunds: Map<Long, List<PaymentRecord>>,
        val promotions: Map<Long, List<BillPromotionRecord>>,
    ) {
        companion object {
            fun load(
                sources: DsfinvkSources,
                exported: List<BillRecord>,
            ): BillGraph {
                val clearingOriginals =
                    exported
                        .filter { it.deletedBillId == null && it.rebooksBillId == null && it.clearsSalesInvoiceId != null }
                        .mapNotNull { bill -> sources.invoices.originalBillIdOfClearing(bill)?.let { bill.id to it } }
                        .toMap()
                val bills = sortedMapOf<Long, BillRecord>()
                val items = mutableListOf<OrderItemRecord>()
                var round = exported
                while (round.isNotEmpty()) {
                    round.forEach { bills[it.id] = it }
                    val roundItems = sources.orderItems.byBills(round.map { it.id })
                    items += roundItems
                    val next =
                        round.flatMap { listOfNotNull(it.deletedBillId, it.rebooksBillId, clearingOriginals[it.id]) } +
                            roundItems.mapNotNull { it.duplicatedFromBillId }
                    round = sources.bills.byIds(next.filterNot { it in bills }.distinct())
                }
                val ids = bills.keys
                return BillGraph(
                    bills = bills,
                    items = items.sortedBy { it.id },
                    clearingOriginals = clearingOriginals,
                    payments = sources.payments.byBills(ids),
                    refunds = sources.payments.refundsOf(ids),
                    promotions = sources.billPromotions.byBills(ids),
                )
            }
        }
    }
}
