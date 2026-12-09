package org.example.project.features.audit.domain.models

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.setup.LogOperation
import org.example.project.core.domain.enums.websocket.ChangeEntityType
import java.util.UUID

/**
 * One stored change-feed row (`entry_log`). A stored type or operation this build does not know reads as
 * [ChangeEntityType.UNKNOWN] / [LogOperation.ERROR] rather than failing the read.
 *
 * @property employeeId The employee who made the change; null for the system.
 */
data class EntryLogRecord(
    val id: Long,
    val type: ChangeEntityType,
    val operation: LogOperation,
    val entityId: String,
    val entityName: String,
    val message: String?,
    val employeeId: UUID?,
    val createdAt: LocalDateTime,
)
