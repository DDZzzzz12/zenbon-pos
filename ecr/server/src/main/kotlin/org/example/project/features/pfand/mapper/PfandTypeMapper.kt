package org.example.project.features.pfand.mapper

import org.example.project.core.domain.dto.pfand.PfandTypeDto
import org.example.project.features.pfand.domain.models.PfandTypeRecord

fun PfandTypeRecord.toResponse() =
    PfandTypeDto.PfandTypeResponseDto(
        id = id,
        name = name,
        depositValue = depositValue.toPlainString(),
        vatClass = vatClass,
        isActive = isActive,
    )
