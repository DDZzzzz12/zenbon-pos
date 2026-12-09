package org.example.project.features.timetracking.mapper

import org.example.project.core.domain.dto.timetracking.CostCenterDto
import org.example.project.features.timetracking.domain.models.CostCenterRecord

fun CostCenterRecord.toResponse(): CostCenterDto.CostCenterResponseDto =
    CostCenterDto.CostCenterResponseDto(
        id = id.toString(),
        code = code,
        name = name,
        isActive = isActive,
    )

fun List<CostCenterRecord>.toListResponse(): CostCenterDto.CostCenterListResponseDto =
    CostCenterDto.CostCenterListResponseDto(
        costCenters = map { it.toResponse() },
        total = size,
    )
