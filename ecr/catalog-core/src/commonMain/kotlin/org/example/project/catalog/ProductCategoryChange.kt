package org.example.project.catalog

import org.example.project.money.Decimal

/** Input for updating a product category; a null [sortPosition] or [visibility] leaves the stored value unchanged. */
data class ProductCategoryChange(
    val name: String,
    val enName: String?,
    val chName: String?,
    val description: String?,
    val isActive: Boolean,
    val sortPosition: Decimal?,
    val visibility: String?,
)
