package org.example.project.features.order.domain.models

import org.example.project.money.Decimal

/**
 * An `item_extras` row: an option captured on order line [orderItemId] at sale time. [productExtrasId] and
 * [groupId] are the option and choice group it was picked from (null on legacy rows); the name, delta and
 * group name are snapshots.
 */
data class ItemExtraRecord(
    val id: Long,
    val orderItemId: Long,
    val productExtrasId: Int?,
    val optionName: String,
    val priceDelta: Decimal,
    val groupName: String?,
    val groupId: Int?,
    val quantity: Int,
)
