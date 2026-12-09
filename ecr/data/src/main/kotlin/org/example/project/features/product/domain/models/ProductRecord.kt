package org.example.project.features.product.domain.models

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.product.ProductType
import org.example.project.money.Decimal

/**
 * A `product` row as the repository reads it, with its category's name (`JOIN product_category`) and
 * its Pfand type's name (`LEFT JOIN pfand_type`); everything that lists or edits products
 * works on this record. [price] has the column's scale four; [code] is `product_code`.
 */
data class ProductRecord(
    val id: Long,
    val productNumber: String,
    val name: String,
    val enName: String?,
    val chName: String?,
    val description: String?,
    val price: Decimal,
    val categoryId: Int,
    val categoryName: String,
    val productType: ProductType,
    val code: String?,
    val isActive: Boolean,
    val updatedAt: LocalDateTime,
    val isDeposit: Boolean,
    val isDepositReturn: Boolean,
    val allowCustomPrice: Boolean,
    val imageUrl: String?,
    val pfandTypeId: Long?,
    val pfandTypeName: String?,
)
