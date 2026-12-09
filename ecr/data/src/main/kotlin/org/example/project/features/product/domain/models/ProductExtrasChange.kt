package org.example.project.features.product.domain.models

import org.example.project.money.Decimal

/** The editable fields of a product extra; a create or update writes all of them. */
data class ProductExtrasChange(
    val name: String,
    val enName: String?,
    val chName: String?,
    val price: Decimal,
    val isActive: Boolean,
)
