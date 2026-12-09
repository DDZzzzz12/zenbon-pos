package org.example.project.features.order.domain.models

import org.example.project.money.Decimal

/**
 * One option to capture on line [orderItemId] (`item_extras`): the option and group it was picked from
 * ([productExtrasId], [groupId]; null on the legacy flat-extras path for the group) and its sale-time name and
 * price delta.
 */
data class NewItemExtra(
    val orderItemId: Long,
    val productExtrasId: Int?,
    val optionName: String,
    val priceDelta: Decimal,
    val groupName: String?,
    val groupId: Int?,
    val quantity: Int,
)
