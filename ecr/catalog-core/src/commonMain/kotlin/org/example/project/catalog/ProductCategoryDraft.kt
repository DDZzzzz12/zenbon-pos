package org.example.project.catalog

import org.example.project.money.Decimal

/** Input for creating a product category; a null [id] lets the database assign one, a null [sortPosition] appends. */
data class ProductCategoryDraft(
    val id: Int?,
    val name: String,
    val enName: String?,
    val chName: String?,
    val description: String?,
    val isActive: Boolean,
    val sortPosition: Decimal?,
    val visibility: String,
)
