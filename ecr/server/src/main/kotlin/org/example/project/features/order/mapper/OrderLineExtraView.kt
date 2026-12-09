package org.example.project.features.order.mapper

import java.math.BigDecimal

/**
 * One option captured on an [OrderLineView]: the option and group it was picked from ([optionId], [groupId];
 * null on legacy rows) and the snapshots taken at sale time.
 */
data class OrderLineExtraView(
    val optionId: Int?,
    val name: String,
    val priceDelta: BigDecimal,
    val groupName: String?,
    val groupId: Int?,
    val quantity: Int,
)
