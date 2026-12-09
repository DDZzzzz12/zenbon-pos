package org.example.project.features.product.domain.models

import kotlinx.datetime.LocalDateTime
import org.example.project.money.Decimal

/**
 * A `product_extras` row as the repository reads it; everything that lists
 * or edits extras works on this record. [price] has the column's scale four.
 */
data class ProductExtrasRecord(
    val id: Int,
    val name: String,
    val enName: String?,
    val chName: String?,
    val price: Decimal,
    val isActive: Boolean,
    val updatedAt: LocalDateTime,
    val linkedProductId: Long?,
)
