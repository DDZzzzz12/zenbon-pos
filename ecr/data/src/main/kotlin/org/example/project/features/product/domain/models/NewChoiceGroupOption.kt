package org.example.project.features.product.domain.models

import org.example.project.money.Decimal

/** One placement `ChoiceGroupRepository.replaceOptions` writes into a group. */
data class NewChoiceGroupOption(
    val optionId: Int,
    val priceDelta: Decimal,
    val sortPosition: Int,
    val isDefault: Boolean,
)
