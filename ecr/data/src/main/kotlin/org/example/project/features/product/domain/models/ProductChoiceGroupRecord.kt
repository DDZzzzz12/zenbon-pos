package org.example.project.features.product.domain.models

import kotlinx.datetime.LocalDateTime

/** One `product_choice_group` row: [groupId] attached to [productId] at [sortPosition] (0 first). */
data class ProductChoiceGroupRecord(
    val productId: Long,
    val groupId: Int,
    val sortPosition: Int,
    val updatedAt: LocalDateTime,
)
