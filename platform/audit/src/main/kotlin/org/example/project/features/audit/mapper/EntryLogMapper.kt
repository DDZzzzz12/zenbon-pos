package org.example.project.features.audit.mapper

import org.example.project.core.domain.dto.setup.EntryLogDto
import org.example.project.features.audit.domain.models.EntryLogRecord

/** [employeeNumber] is the number of the record's employee; an unknown or system actor is "UNKOWN" (kept as is). */
fun EntryLogRecord.toResponseDto(employeeNumber: String?): EntryLogDto.EntryLogResponseDto =
    EntryLogDto.EntryLogResponseDto(
        id = this.id,
        type = this.type.name,
        operation = this.operation.name,
        entityId = this.entityId,
        entityName = this.entityName,
        message = this.message,
        userId = employeeNumber ?: "UNKOWN",
        createdAt = this.createdAt.toString(),
    )
