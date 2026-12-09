package org.example.project.features.table.domain.models

/** The floor-plan geometry of table [tableId], written whole by a position update. */
data class TablePositionChange(
    val tableId: Long,
    val positionX: Float?,
    val positionY: Float?,
    val rotation: Float?,
    val width: Float?,
    val height: Float?,
)
