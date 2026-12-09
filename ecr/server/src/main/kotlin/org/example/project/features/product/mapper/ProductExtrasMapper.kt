/**
 * Product extras record to DTO mapping.
 *
 * @since 1.0.0
 * @author Generated with Claude Code
 */
package org.example.project.features.product.mapper

import org.example.project.core.domain.dto.product.ProductExtrasDto
import org.example.project.features.product.domain.models.ProductExtrasRecord
import org.example.project.utils.formatter.formatDecimal
import org.example.project.utils.toBigDecimal

/**
 * Converts a [ProductExtrasRecord] to [ProductExtrasDto.ProductExtrasResponseDto]; the price is printed
 * with two places, HALF_UP, as the wire always carried it.
 *
 * [currency] is the shop's configured ISO 4217 code, resolved once per request by the calling
 * service. Required rather than defaulted, so a mapper can never silently fall back to "EUR".
 */
fun ProductExtrasRecord.toResponse(currency: String): ProductExtrasDto.ProductExtrasResponseDto =
    ProductExtrasDto.ProductExtrasResponseDto(
        id = this.id,
        name = this.name,
        en = this.enName,
        ch = this.chName,
        price = formatDecimal(this.price.toBigDecimal()),
        isActive = this.isActive,
        currency = currency,
    )
