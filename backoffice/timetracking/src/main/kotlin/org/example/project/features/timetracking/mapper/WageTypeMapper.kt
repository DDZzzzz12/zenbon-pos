package org.example.project.features.timetracking.mapper

import org.example.project.core.domain.dto.timetracking.WageTypeDto
import org.example.project.features.timetracking.domain.models.WageTypeRecord

fun WageTypeRecord.toResponse(): WageTypeDto.WageTypeResponseDto =
    WageTypeDto.WageTypeResponseDto(
        id = id.toString(),
        code = code,
        name = name,
        description = description,
        isDefault = isDefault,
    )

fun List<WageTypeRecord>.toListResponse(): WageTypeDto.WageTypeListResponseDto =
    WageTypeDto.WageTypeListResponseDto(
        wageTypes = map { it.toResponse() },
        total = size,
    )
