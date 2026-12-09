package org.example.project.features.table.domain.models

import org.example.project.core.domain.enums.room.RoomElementType

/** Optional list filters; a null field does not filter. */
data class RoomElementFilter(
    val elementType: RoomElementType? = null,
    val locationTypeId: Long? = null,
)
