package org.example.project.features.order.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.product.ProductType
import org.example.project.db.DatabaseEngine
import org.example.project.ecr.db.EcrDatabases
import org.example.project.features.order.domain.models.ItemExtraRecord
import org.example.project.features.order.domain.models.NewItemExtra
import org.example.project.features.order.domain.models.NewOrderItem
import org.example.project.features.order.domain.models.OrderItemRecord
import org.example.project.features.order.domain.repository.OrderItemRepository
import org.example.project.money.Decimal
import org.example.project.utils.formatter.currentTimeStamp
import org.example.project.utils.readInChunks

/**
 * [OrderItemRepository] on any [DatabaseEngine] through the shared queries (`OrderItem.sq`, `ItemExtras.sq`), inside
 * the caller's transaction. Never opens a transaction; the calling service owns it. [now] is the clock the
 * repository's writes stamp with.
 */
class OrderItemRepositoryImpl(
    private val engine: DatabaseEngine,
    private val now: () -> LocalDateTime = ::currentTimeStamp,
) : OrderItemRepository {
    private val database = EcrDatabases.create(engine.driver)
    private val queries = database.orderItemQueries
    private val extrasQueries = database.itemExtrasQueries

    override fun findById(id: Long): OrderItemRecord? = queries.selectById(id, ::record).executeAsOneOrNull()

    override fun findByIds(ids: Collection<Long>): List<OrderItemRecord> {
        if (ids.isEmpty()) return emptyList()
        return ids.readInChunks { chunk -> queries.selectByIds(chunk, ::record).executeAsList() }.sortedBy { it.id }
    }

    override fun countBySession(sessionId: Long): Long = queries.countBySession(sessionId).executeAsOne()

    override fun bySession(
        sessionId: Long,
        status: ItemStatus?,
    ): List<OrderItemRecord> = queries.selectBySession(sessionId, status?.name, ::record).executeAsList()

    override fun byOrders(orderIds: Collection<Long>): List<OrderItemRecord> =
        orderIds.readInChunks { chunk -> queries.selectByOrders(chunk, ::record).executeAsList() }.sortedBy { it.id }

    override fun byBills(billIds: Collection<Long>): List<OrderItemRecord> =
        billIds.readInChunks { chunk -> queries.selectByBills(chunk, ::record).executeAsList() }.sortedBy {
            it.id
        }

    override fun billSources(billIds: Collection<Long>): Map<Long, List<Long?>> =
        billIds
            .readInChunks { chunk -> queries.selectBillSources(chunk).executeAsList() }
            .groupBy({ checkNotNull(it.bill_id) { "selectBillSources returned a line without a bill" } }, { it.duplicated_from_bill_id })

    override fun extrasOf(itemIds: Collection<Long>): Map<Long, List<ItemExtraRecord>> =
        itemIds
            .readInChunks { chunk -> extrasQueries.selectByItems(chunk, ::extraRecord).executeAsList() }
            .groupBy { it.orderItemId }

    override fun moveToSession(
        ids: Collection<Long>,
        sessionId: Long,
        transferred: Boolean,
    ): Int {
        if (ids.isEmpty()) return 0
        val distinct = ids.distinct()
        val rows =
            if (transferred) {
                queries.moveToSessionTransferred(sessionId = sessionId, ids = distinct)
            } else {
                queries.moveToSession(sessionId = sessionId, ids = distinct)
            }
        return rows.value.toInt()
    }

    override fun moveOrdersToSession(
        orderIds: Collection<Long>,
        sessionId: Long,
    ): Int {
        if (orderIds.isEmpty()) return 0
        return queries.moveOrdersToSession(sessionId = sessionId, ids = orderIds.distinct()).value.toInt()
    }

    override fun cancelOpen(ids: Collection<Long>): Int {
        if (ids.isEmpty()) return 0
        return queries.cancelOpen(ids = ids.distinct()).value.toInt()
    }

    override fun setStatus(
        ids: Collection<Long>,
        status: ItemStatus,
    ): Int {
        if (ids.isEmpty()) return 0
        return queries.setStatus(status = status.name, ids = ids.distinct()).value.toInt()
    }

    override fun insert(item: NewOrderItem): Long {
        queries.insert(
            orderId = item.orderId,
            sessionId = item.sessionId,
            productId = item.productId,
            unitPrice = item.unitPrice,
            finalPrice = item.finalPrice,
            vatId = item.vatId,
            discount = item.discount,
            customPrice = item.customPrice,
            takeAway = item.takeAway,
            transferred = item.transferred,
            sideNotes = item.sideNotes,
            duplicatedFromBillId = item.duplicatedFromBillId,
        )
        return engine.sql.lastInsertId()
    }

    override fun lockForBill(
        ids: Collection<Long>,
        sessionId: Long,
    ): Int {
        if (ids.isEmpty()) return 0
        return queries.lockForBill(sessionId = sessionId, ids = ids.distinct()).value.toInt()
    }

    override fun markPaid(
        ids: Collection<Long>,
        billId: Long,
    ): Int {
        if (ids.isEmpty()) return 0
        return queries.markPaid(billId = billId, ids = ids.distinct()).value.toInt()
    }

    override fun insertExtras(extras: List<NewItemExtra>) {
        extras.forEach { extra ->
            extrasQueries.insert(
                orderItemId = extra.orderItemId,
                productExtrasId = extra.productExtrasId?.toLong(),
                optionName = extra.optionName,
                priceDelta = extra.priceDelta,
                groupName = extra.groupName,
                quantity = extra.quantity.toLong(),
                groupId = extra.groupId?.toLong(),
            )
        }
    }

    @Suppress("LongParameterList") // the column list of a t_order_item row with its product and VAT
    private fun record(
        id: Long,
        orderId: Long?,
        sessionId: Long,
        billId: Long?,
        productId: Long,
        productNumber: String,
        productName: String,
        productEnName: String?,
        productChName: String?,
        productType: String,
        unitPrice: Decimal,
        finalPrice: Decimal,
        itemStatus: String,
        vatId: String,
        vatClass: String,
        vatRate: Decimal,
        discount: Decimal,
        customPrice: Boolean,
        takeAway: Boolean,
        transferred: Boolean,
        sideNotes: String?,
        duplicatedFromBillId: Long?,
    ) = OrderItemRecord(
        id = id,
        orderId = orderId,
        sessionId = sessionId,
        billId = billId,
        productId = productId,
        productNumber = productNumber,
        productName = productName,
        productEnName = productEnName,
        productChName = productChName,
        productType = ProductType.valueOf(productType),
        unitPrice = unitPrice,
        finalPrice = finalPrice,
        itemStatus = ItemStatus.valueOf(itemStatus),
        vatId = vatId,
        vatClass = vatClass,
        vatRate = vatRate,
        discount = discount,
        customPrice = customPrice,
        takeAway = takeAway,
        transferred = transferred,
        sideNotes = sideNotes,
        duplicatedFromBillId = duplicatedFromBillId,
    )

    @Suppress("LongParameterList") // the column list of an item_extras row
    private fun extraRecord(
        id: Long,
        orderItemId: Long,
        productExtrasId: Long?,
        optionName: String,
        priceDelta: Decimal,
        groupName: String?,
        groupId: Long?,
        quantity: Long,
    ) = ItemExtraRecord(
        id = id,
        orderItemId = orderItemId,
        productExtrasId = productExtrasId?.toInt(),
        optionName = optionName,
        priceDelta = priceDelta,
        groupName = groupName,
        groupId = groupId?.toInt(),
        quantity = quantity.toInt(),
    )
}
