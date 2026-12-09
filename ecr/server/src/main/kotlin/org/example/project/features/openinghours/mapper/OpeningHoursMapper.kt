package org.example.project.features.openinghours.mapper

import org.example.project.core.domain.dto.openinghours.OpeningHoursDto
import org.example.project.features.openinghours.domain.models.OpeningHoursOverrideRecord
import org.example.project.features.openinghours.domain.models.OpeningHoursRecord

fun OpeningHoursRecord.toResponse(): OpeningHoursDto.WeeklyResponseDto =
    OpeningHoursDto.WeeklyResponseDto(
        id = this.id,
        dayOfWeek = this.dayOfWeek,
        openTime = this.openTime.toString(),
        closeTime = this.closeTime.toString(),
        isClosed = this.isClosed,
        shopId = this.shopId,
        createdAt = this.createdAt.toString(),
    )

fun OpeningHoursOverrideRecord.toResponse(): OpeningHoursDto.OverrideResponseDto =
    OpeningHoursDto.OverrideResponseDto(
        id = this.id,
        overrideDate = this.overrideDate.toString(),
        openTime = this.openTime?.toString(),
        closeTime = this.closeTime?.toString(),
        isClosed = this.isClosed,
        reason = this.reason,
        shopId = this.shopId,
        createdAt = this.createdAt.toString(),
    )
