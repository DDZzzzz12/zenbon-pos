package org.example.project.features.product.domain.models

import org.example.project.core.domain.enums.product.ProductType
import org.example.project.money.Decimal

/**
 * The editable fields of a product; a create or update writes all of them. `is_deposit`,
 * `is_deposit_return` and `product_code` are not among them: a create writes `FALSE`/`FALSE`/`NULL`
 * and an update leaves them as they are (only the Pfand provisioning sets the flags).
 */
data class ProductChange(
    val productNumber: String,
    val name: String,
    val enName: String?,
    val chName: String?,
    val description: String?,
    val price: Decimal,
    val categoryId: Int,
    val productType: ProductType,
    val isActive: Boolean,
    val allowCustomPrice: Boolean,
    val imageUrl: String?,
    val pfandTypeId: Long?,
)
