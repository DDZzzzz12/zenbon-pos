package org.example.project.features.table.domain.models

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.room.RoomElementType

/** A stored floor-plan element: the `room_element` row as the repository reads it. */
data class RoomElementRecord(
    val id: Long,
    val elementType: RoomElementType,
    val positionX: Float,
    val positionY: Float,
    val width: Float,
    val height: Float,
    val rotation: Float,
    val locationTypeId: Long,
    val metadata: String?,
    val createdAt: LocalDateTime,
    val updatedAt: LocalDateTime,
)
