/**
 * Room element record to DTO mapping.
 *
 * @since 1.0.0
 * @author Generated with Claude Code
 */
package org.example.project.features.table.mapper

import org.example.project.core.domain.dto.table.RoomElementDto
import org.example.project.features.table.domain.models.RoomElementRecord

/** Converts a [RoomElementRecord] to [RoomElementDto.RoomElementResponseDto]. */
fun RoomElementRecord.toResponse(): RoomElementDto.RoomElementResponseDto =
    RoomElementDto.RoomElementResponseDto(
        id = id,
        elementType = elementType.name,
        positionX = positionX,
        positionY = positionY,
        width = width,
        height = height,
        rotation = rotation,
        locationTypeId = locationTypeId,
        metadata = metadata,
    )
