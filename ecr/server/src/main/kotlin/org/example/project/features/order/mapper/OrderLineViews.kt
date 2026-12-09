package org.example.project.features.order.mapper

import org.example.project.features.order.domain.models.ItemExtraRecord
import org.example.project.features.order.domain.models.OrderItemRecord
import org.example.project.utils.toBigDecimal

/** The record's [OrderLineView] with [extras], its options (`OrderItemRepository.extrasOf`), at the column scales. */
fun OrderItemRecord.toLineView(extras: List<ItemExtraRecord>): OrderLineView =
    OrderLineView(
        id = id,
        orderId = orderId,
        productId = productId,
        productNumber = productNumber,
        productName = productName,
        productEnName = productEnName,
        productChName = productChName,
        productType = productType,
        unitPrice = unitPrice.toBigDecimal(),
        finalPrice = finalPrice.toBigDecimal(),
        itemStatus = itemStatus,
        vatId = vatId,
        vatClass = vatClass,
        vatRate = vatRate.toBigDecimal(),
        discount = discount.toBigDecimal(),
        customPrice = customPrice,
        takeAway = takeAway,
        transferred = transferred,
        sideNotes = sideNotes,
        extras =
            extras.map { extra ->
                OrderLineExtraView(
                    optionId = extra.productExtrasId,
                    name = extra.optionName,
                    priceDelta = extra.priceDelta.toBigDecimal(),
                    groupName = extra.groupName,
                    groupId = extra.groupId,
                    quantity = extra.quantity,
                )
            },
    )
