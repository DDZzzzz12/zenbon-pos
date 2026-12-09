package org.example.project.features.product.domain.models

import kotlinx.datetime.LocalDateTime
import org.example.project.money.Decimal

/**
 * A `choice_group_option` row: extra [optionId] placed in group [groupId]. [priceDelta] is this
 * placement's own surcharge (the same extra may sit in two groups at different deltas), at the column's
 * scale four; an order line snapshots it.
 */
data class ChoiceGroupOptionRecord(
    val groupId: Int,
    val optionId: Int,
    val priceDelta: Decimal,
    val sortPosition: Int,
    val isDefault: Boolean,
    val updatedAt: LocalDateTime,
)
