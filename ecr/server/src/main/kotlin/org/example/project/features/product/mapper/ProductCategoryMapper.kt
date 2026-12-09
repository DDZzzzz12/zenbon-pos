/**
 * Product category record to DTO mapping.
 *
 * Converts the framework-free [ProductCategoryRecord] read from the catalog repository into its API response DTO.
 */
package org.example.project.features.product.mapper

import org.example.project.catalog.ProductCategoryRecord
import org.example.project.core.domain.dto.product.ProductCategoryDto

/**
 * Converts a [ProductCategoryRecord] to a ProductCategoryResponseDto. The DTO's `sortPosition` is an
 * ordering ratio carried as a Double, so the stored decimal is converted lossily at this boundary only.
 */
fun ProductCategoryRecord.toResponse(): ProductCategoryDto.ProductCategoryResponseDto =
    ProductCategoryDto.ProductCategoryResponseDto(
        id = this.id,
        name = this.name,
        en = this.enName,
        ch = this.chName,
        description = this.description,
        isActive = this.isActive,
        sortPosition = this.sortPosition.toDoubleLossy(),
        updatedAt = this.updatedAt.toString(),
        visibility = this.visibility,
    )
