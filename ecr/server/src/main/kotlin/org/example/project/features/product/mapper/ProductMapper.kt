/**
 * Product record to DTO mapping.
 *
 * @since 1.0.0
 * @author Generated with Claude Code
 */
package org.example.project.features.product.mapper

import org.example.project.core.domain.dto.product.ProductDto
import org.example.project.features.product.domain.models.ProductRecord
import org.example.project.utils.formatter.formatDecimal
import org.example.project.utils.toBigDecimal

/**
 * Converts a [ProductRecord] to [ProductDto.ProductResponseDto]; the price is printed with two places,
 * HALF_UP, as the wire always carried it.
 *
 * [currency] is the shop's configured ISO 4217 code. It is a required parameter, not a default,
 * so it can only come from the service that resolved it once for the whole request — a mapper
 * that silently fell back to "EUR" would be indistinguishable from a correct one.
 */
fun ProductRecord.toResponse(currency: String): ProductDto.ProductResponseDto =
    ProductDto.ProductResponseDto(
        id = this.id,
        productNumber = this.productNumber,
        name = this.name,
        en = this.enName,
        ch = this.chName,
        description = this.description,
        price = formatDecimal(this.price.toBigDecimal()),
        categoryId = this.categoryId,
        categoryName = this.categoryName,
        productType = this.productType.name,
        isActive = this.isActive,
        allowCustomPrice = this.allowCustomPrice,
        imageUrl = this.imageUrl,
        isDeposit = this.isDeposit,
        isDepositReturn = this.isDepositReturn,
        pfandTypeId = this.pfandTypeId,
        pfandTypeName = this.pfandTypeName,
        currency = currency,
    )
