package org.example.project.features.promotion.mapper

import org.example.project.core.domain.dto.promotion.PromotionDto
import org.example.project.features.bill.mapper.BillPromotionView
import org.example.project.features.promotion.domain.models.PromotionRecord
import org.example.project.utils.formatter.formatDecimal
import org.example.project.utils.toBigDecimal

/** [createdByNumber] is the creator's employee number, which the record (holding the id) cannot know. */
fun PromotionRecord.toResponseDto(createdByNumber: String): PromotionDto.PromotionResponseDto =
    PromotionDto.PromotionResponseDto(
        id = this.id,
        name = this.name,
        description = this.description,
        discountType = this.discountType.name,
        discountValue = formatDecimal(this.discountValue.toBigDecimal()),
        scope = this.scope.name,
        targetProductId = this.targetProductId,
        targetProductName = this.targetProductName,
        isMultiUse = this.isMultiUse,
        combinable = this.combinable,
        validFrom = this.validFrom.toString(),
        validUntil = this.validUntil?.toString(),
        isActive = this.isActive,
        createdBy = createdByNumber,
        createdAt = this.createdAt.toString(),
    )

/** A promotion applied to a bill as its DTO. */
fun BillPromotionView.toResponseDto(): PromotionDto.BillPromotionResponseDto =
    PromotionDto.BillPromotionResponseDto(
        id = this.id,
        promotionId = this.promotionId,
        promotionName = this.promotionName,
        orderItemId = this.orderItemId,
        deductedAmount = formatDecimal(this.deductedAmount),
        appliedBy = this.appliedByNumber,
        appliedAt = this.appliedAt.toString(),
    )
