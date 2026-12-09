package org.example.project.testutils.seed.sales

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.promotion.DiscountType
import org.example.project.core.domain.enums.promotion.PromotionScope
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.db.DatabaseEngine
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.order.domain.models.NewOrderItem
import org.example.project.features.order.domain.repository.OrderItemRepository
import org.example.project.features.payment.domain.repository.PaymentTypeRepository
import org.example.project.features.pfand.domain.repository.PfandTypeRepository
import org.example.project.features.product.domain.models.ChoiceGroupChange
import org.example.project.features.product.domain.models.NewChoiceGroupOption
import org.example.project.features.product.domain.models.ProductChange
import org.example.project.features.product.domain.models.ProductExtrasChange
import org.example.project.features.product.domain.repository.ChoiceGroupRepository
import org.example.project.features.product.domain.repository.ProductChoiceGroupRepository
import org.example.project.features.product.domain.repository.ProductExtrasRepository
import org.example.project.features.product.domain.repository.ProductRepository
import org.example.project.features.promotion.data.repository.PromotionRepositoryImpl
import org.example.project.features.promotion.domain.models.PromotionChange
import org.example.project.features.tse.domain.models.NewTseTransaction
import org.example.project.features.tse.domain.models.TseTransactionRecord
import org.example.project.features.tse.domain.models.TseTransactionResult
import org.example.project.features.tse.domain.models.TseTransactionState
import org.example.project.features.tse.domain.repository.TseTransactionRepository
import org.example.project.money.Decimal
import org.example.project.testutils.seed.SeededSession
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.openSession
import org.example.project.utils.formatter.currentTimeStamp
import java.util.UUID

// Sales fixtures on [TestSeed] (step 5 S4e, the bill/order/promotion/printer folders): promotions of any shape, a
// product's price change, order lines with every column a test pins, and tender flags, all through the production
// repositories.

/** A promotion written by `PromotionRepositoryImpl.create` (as `ServicesModule` builds it), created by [createdBy]; its id. */
fun TestSeed.promotion(
    name: String,
    discountType: DiscountType,
    discountValue: String,
    scope: PromotionScope,
    createdBy: UUID,
    targetProductId: Long? = null,
    isMultiUse: Boolean = false,
    combinable: Boolean = true,
    validFrom: LocalDateTime = currentTimeStamp(),
    validUntil: LocalDateTime? = null,
    isActive: Boolean = true,
    description: String? = null,
): Long =
    write {
        PromotionRepositoryImpl(repository<DatabaseEngine>())
            .create(
                PromotionChange(
                    name = name,
                    description = description,
                    discountType = discountType,
                    discountValue = Decimal.parse(discountValue),
                    scope = scope,
                    targetProductId = targetProductId,
                    isMultiUse = isMultiUse,
                    combinable = combinable,
                    validFrom = validFrom,
                    validUntil = validUntil,
                    isActive = isActive,
                ),
                createdBy,
            ).id
    }

/** Rewrites promotion [id] with [edit] applied to its stored fields (`PromotionRepositoryImpl.update`). */
fun TestSeed.updatePromotion(
    id: Long,
    edit: (PromotionChange) -> PromotionChange,
) = write {
    val promotions = PromotionRepositoryImpl(repository<DatabaseEngine>())
    val p = promotions.findById(id) ?: error("no promotion $id")
    val stored =
        PromotionChange(
            name = p.name,
            description = p.description,
            discountType = p.discountType,
            discountValue = p.discountValue,
            scope = p.scope,
            targetProductId = p.targetProductId,
            isMultiUse = p.isMultiUse,
            combinable = p.combinable,
            validFrom = p.validFrom,
            validUntil = p.validUntil,
            isActive = p.isActive,
        )
    promotions.update(id, edit(stored)) ?: error("promotion $id vanished")
}

/** Rewrites product [productId] with [edit] applied to its stored fields (`ProductRepository.update`). */
fun TestSeed.updateProduct(
    productId: Long,
    edit: (ProductChange) -> ProductChange,
) = write {
    val products = repository<ProductRepository>()
    val p = products.findById(productId) ?: error("no product $productId")
    val stored =
        ProductChange(
            productNumber = p.productNumber,
            name = p.name,
            enName = p.enName,
            chName = p.chName,
            description = p.description,
            price = p.price,
            categoryId = p.categoryId,
            productType = p.productType,
            isActive = p.isActive,
            allowCustomPrice = p.allowCustomPrice,
            imageUrl = p.imageUrl,
            pfandTypeId = p.pfandTypeId,
        )
    products.update(productId, edit(stored)) ?: error("product $productId vanished")
}

/** Sets product [productId]'s catalog price to [price] (`ProductRepository.update`, every other field kept). */
fun TestSeed.setProductPrice(
    productId: Long,
    price: String,
) = updateProduct(productId) { it.copy(price = Decimal.parse(price)) }

/** An active Pfand type (`PfandTypeRepository.create`); its id. */
fun TestSeed.pfandType(
    name: String,
    depositValue: String,
    vatClass: String,
): Long = write { repository<PfandTypeRepository>().create(name, Decimal.parse(depositValue), vatClass).id }

/**
 * One order line in session [sessionId] with every column a sales test pins (`OrderItemRepository.insert`, then
 * [status] when not OPEN); its id. [discount] is the charged fraction (`1` = no discount).
 */
fun TestSeed.orderLine(
    sessionId: Long,
    productId: Long,
    vatId: String,
    unitPrice: String,
    finalPrice: String = unitPrice,
    status: ItemStatus = ItemStatus.OPEN,
    discount: String = "1",
    customPrice: Boolean = false,
    takeAway: Boolean = false,
    sideNotes: String? = null,
    orderId: Long? = null,
): Long =
    write {
        val items = repository<OrderItemRepository>()
        val id =
            items.insert(
                NewOrderItem(
                    orderId = orderId,
                    sessionId = sessionId,
                    productId = productId,
                    unitPrice = Decimal.parse(unitPrice),
                    finalPrice = Decimal.parse(finalPrice),
                    vatId = vatId,
                    discount = Decimal.parse(discount),
                    customPrice = customPrice,
                    takeAway = takeAway,
                    sideNotes = sideNotes,
                ),
            )
        if (status != ItemStatus.OPEN) items.setStatus(listOf(id), status)
        id
    }

/** An "auf Rechnung" tender (`createsReceivable`); its id. */
fun TestSeed.receivablePaymentType(name: String): Long =
    write { repository<PaymentTypeRepository>().createPaymentType(name, isCash = false, isActive = true, createsReceivable = true).id }

/**
 * `TestData.createZBonFullDay`: a Z-Bon of shop [shopId] by [employeeId] spanning today 00:00:00–23:59:59, every
 * figure zero, created now, number [nummer]. Through the row builder: a closing is only ever written by the Z-Bon
 * service, which would also close the day it covers. Its `zbon_id`.
 */
fun TestSeed.zBonFullDay(
    shopId: Long,
    employeeId: UUID,
    nummer: Long = 1L,
): Long {
    val now = currentTimeStamp()
    return zBon(shopId, employeeId, LocalDateTime(now.year, now.month, now.day, 0, 0, 0), LocalDateTime(now.year, now.month, now.day, 23, 59, 59), nummer, now)
}

/** A zero Z-Bon of shop [shopId] by [employeeId] over `[start, end]`, created at [createdAt], number [nummer] (the row builder). */
fun TestSeed.zBon(
    shopId: Long,
    employeeId: UUID,
    start: LocalDateTime,
    end: LocalDateTime,
    nummer: Long,
    createdAt: LocalDateTime = end,
): Long {
    val zero = java.math.BigDecimal.ZERO
    return rows.insert(
        "zbon",
        "shop_info_id" to shopId,
        "employee_id" to employeeId,
        "start_time" to start,
        "end_time" to end,
        "cancelled_amount" to zero,
        "total_discounts" to zero,
        "total_pos_revenue" to zero,
        "admin_tip_revenue" to zero,
        "opening_balance" to zero,
        "expenses" to zero,
        "cash_revenue" to zero,
        "closing_balance" to zero,
        "created_at" to createdAt,
        "training_revenue" to zero,
        "training_bill_count" to 0,
        "refund_amount" to zero,
        "storno_bill_count" to 0,
        "zbon_nummer" to nummer,
    )
}

/**
 * A FINISHED `tse_transaction` row as a quick-signed (SIMULATION) answer leaves it: `TseTransactionRepository.insert`
 * of [serial], [number], [processType] and the Vorgang ([referenceId], [entityType]) started at [startTime], then
 * `recordResult` with [endTime] (and [signature], [signatureCounter] when given). The record as stored.
 */
fun TestSeed.simulatedTseTransaction(
    serial: String,
    number: Long,
    processType: String?,
    referenceId: String?,
    entityType: String?,
    startTime: LocalDateTime? = currentTimeStamp(),
    endTime: LocalDateTime? = currentTimeStamp(),
    mode: TseMode = TseMode.SIMULATION,
    signature: String? = null,
    signatureCounter: Long? = null,
    processDataHash: String? = null,
    clientId: String? = null,
    tseTimestamp: Long? = null,
    tseStartTimestamp: Long? = null,
): TseTransactionRecord =
    write {
        val transactions = repository<TseTransactionRepository>()
        val inserted =
            transactions.insert(
                NewTseTransaction(
                    tseSerialNumber = serial,
                    transactionNumber = number,
                    processType = processType,
                    processDataHash = processDataHash,
                    signature = signature,
                    startTime = startTime,
                    clientId = clientId,
                    tseMode = mode,
                    tseStartTimestamp = tseStartTimestamp,
                    referenceId = referenceId,
                    entityType = entityType,
                    state = TseTransactionState.FINISHED,
                    logTimeFormat = null,
                ),
            )
        transactions.recordResult(
            inserted.id,
            TseTransactionResult(endTime = endTime, signatureCounter = signatureCounter, tseTimestamp = tseTimestamp),
        ) ?: error("tse_transaction ${inserted.id} vanished")
    }

/**
 * `TestData.createTableWithSession(tableNumber, locationTypeId = …)`: the cashier `tbl_<number>`, a table of location
 * type [locationTypeId] and an open session on it owned by [owner] (the cashier when null); the table occupied.
 */
fun TestSeed.tableWithSessionAt(
    tableNumber: String,
    locationTypeId: Long,
    owner: UUID? = null,
    training: Boolean = false,
): SeededSession {
    val cashier = cashier(employeeNumber = "TBL_$tableNumber", username = "tbl_$tableNumber")
    val table = table(tableNumber, locationTypeId = locationTypeId)
    return SeededSession(table.id, openSession(table.id, owner ?: cashier.id, training))
}

/** The owner of session [sessionId] (`TableSessionRepository.findById`). */
fun TestSeed.sessionOwner(sessionId: Long): UUID =
    read { repository<org.example.project.features.table.domain.repository.TableSessionRepository>().findById(sessionId) }?.employeeId
        ?: error("no session $sessionId")

/** Puts employee [id] in (or takes them out of) the rotation pool (`EmployeeRepository.setRotationPool`). */
fun TestSeed.setRotationPool(
    id: UUID,
    enabled: Boolean = true,
) = write { repository<EmployeeRepository>().setRotationPool(id, enabled) ?: error("no employee $id") }

/**
 * Flags product [productId] as a deposit line (`is_deposit`), as the H2 fixtures did on a hand-made product. Through
 * the row builder: only `PfandBackingProductRepository` writes the flag, and only on its own `PFAND-<id>` products.
 */
fun TestSeed.markDeposit(productId: Long) {
    check(rows.update("product", mapOf("is_deposit" to true), mapOf("id" to productId)) == 1L) { "no product $productId" }
}

/**
 * One option [optionName] (its own price [extraPrice]) placed at [delta] in a new active group [groupName] of
 * [min]..[max] picks, the group set as product [productId]'s only group (`ProductExtrasRepository.create`,
 * `ChoiceGroupRepository.create`/`replaceOptions`, `ProductChoiceGroupRepository.replaceForProduct`, in that order, in
 * one transaction). Returns (option id, group id).
 */
fun TestSeed.singleOptionGroup(
    productId: Long,
    optionName: String,
    groupName: String,
    delta: String,
    extraPrice: String = delta,
    min: Int = 0,
    max: Int = 1,
): Pair<Int, Int> =
    write {
        val groups = repository<ChoiceGroupRepository>()
        val option = repository<ProductExtrasRepository>().create(ProductExtrasChange(optionName, null, null, Decimal.parse(extraPrice), true))
        val group = groups.create(ChoiceGroupChange(groupName, null, null, minSelections = min, maxSelections = max, isActive = true))
        groups.replaceOptions(group.id, listOf(NewChoiceGroupOption(option.id, Decimal.parse(delta), 0, false)))
        repository<ProductChoiceGroupRepository>().replaceForProduct(productId, listOf(group.id))
        option.id to group.id
    }

/** Sets payment type [id] active or not (`PaymentTypeRepository.updatePaymentType`). */
fun TestSeed.setPaymentTypeActive(
    id: Long,
    active: Boolean,
) = write { repository<PaymentTypeRepository>().updatePaymentType(id, isActive = active) ?: error("no payment type $id") }
