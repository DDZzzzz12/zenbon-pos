package org.example.project.catalog

import kotlinx.datetime.LocalDateTime
import org.example.project.money.Decimal

/** A stored product category as read from the catalog repository. */
data class ProductCategoryRecord(
    val id: Int,
    val name: String,
    val enName: String?,
    val chName: String?,
    val description: String?,
    val isActive: Boolean,
    val sortPosition: Decimal,
    val updatedAt: LocalDateTime,
    val visibility: String,
)
