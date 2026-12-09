package org.example.project.features.table.domain.models

import org.example.project.core.domain.enums.room.RoomElementType

/** The writable columns of a `room_element` row; an update writes all of them. */
data class RoomElementValues(
    val elementType: RoomElementType,
    val positionX: Float,
    val positionY: Float,
    val width: Float,
    val height: Float,
    val rotation: Float,
    val locationTypeId: Long,
    val metadata: String?,
)
