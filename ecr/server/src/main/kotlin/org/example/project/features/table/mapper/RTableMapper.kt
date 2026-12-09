/**
 * Restaurant table record to DTO mapping functions.
 *
 * @since 1.0.0
 * @author Generated with Claude Code
 */
package org.example.project.features.table.mapper

import org.example.project.core.domain.dto.table.RTableDto
import org.example.project.features.table.domain.models.RTableRecord

/**
 * The response for a stored table. [currentEmployeeNumber] is the number of the current session's owner and
 * [openAmount] the current session's open total as printed; both null when there is no session. A completed
 * current session still counts as `hasActiveSession`.
 */
fun RTableRecord.toResponse(
    currentEmployeeNumber: String?,
    openAmount: String?,
): RTableDto.RTableResponseDto =
    RTableDto.RTableResponseDto(
        id = id,
        tableNumber = tableNumber,
        seats = seats,
        locationTypeId = locationTypeId,
        locationTypeName = locationTypeName,
        locationTypeEnglishName = locationTypeEnglishName,
        locationTypeChineseName = locationTypeChineseName,
        isVirtual = isVirtual,
        isTakeaway = isTakeaway,
        tableStatus = tableStatus.name,
        currentSessionId = currentSession?.id,
        hasActiveSession = currentSession != null,
        positionX = positionX,
        positionY = positionY,
        rotation = rotation,
        width = width,
        height = height,
        currentEmployeeNumber = currentEmployeeNumber,
        isTraining = currentSession?.isTraining ?: false,
        isActive = isActive,
        assignmentPriority = assignmentPriority,
        openAmount = openAmount,
        isSystem = isSystem,
    )
