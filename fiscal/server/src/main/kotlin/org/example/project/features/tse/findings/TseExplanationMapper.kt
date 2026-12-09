package org.example.project.features.tse.findings

import org.example.project.core.domain.dto.tse.TseExplanationDto
import org.example.project.features.tse.domain.models.TseExplanationRecord

/**
 * The wire form of a register entry. [numbers] maps an employee id, as the lower-case canonical UUID string,
 * to its employee number; the stored author id is looked up verbatim, so an id stored in another spelling
 * (or not a UUID at all) gets no number.
 */
fun TseExplanationRecord.toDto(numbers: Map<String, String>): TseExplanationDto.ExplanationDto =
    TseExplanationDto.ExplanationDto(
        id = id,
        tseSerialHex = tseSerialHex,
        tanrFrom = tanrFrom,
        tanrTo = tanrTo,
        category = category,
        text = text,
        source = source,
        createdAt = createdAt.toString(),
        createdByEmployeeId = createdByEmployeeId,
        createdByEmployeeNumber = createdByEmployeeId?.let { numbers[it] },
        supersedesId = supersedesId,
    )
