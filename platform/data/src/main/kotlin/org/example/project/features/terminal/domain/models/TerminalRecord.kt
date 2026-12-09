package org.example.project.features.terminal.domain.models

import kotlinx.datetime.LocalDateTime

/**
 * A `terminals` row as plain data: what [org.example.project.features.terminal.domain.repository.TerminalRepository]
 * returns. [clientId] is the `terminal_id` column (`TER-NNN`, the TSE client id); [deviceId] is null while
 * the terminal is unbound. [role] and [clientKind] hold the stored names of `TerminalRole` and `ClientKind`.
 */
data class TerminalRecord(
    val id: Long,
    val deviceId: String?,
    val clientId: String,
    val name: String?,
    val terminalBrand: String?,
    val terminalModel: String?,
    val terminalSerialNr: String?,
    val terminalSwBrand: String,
    val terminalSwVersion: String?,
    val isActive: Boolean,
    val tseClientRegistered: Boolean,
    val role: String,
    val clientKind: String,
    val fiscal: Boolean,
    val deviceTokenHash: String?,
    val deviceTokenExpiresAt: LocalDateTime?,
    val boundAt: LocalDateTime?,
    val location: String?,
    val displayConfig: String?,
    val shopInfoId: Long?,
    val registeredAt: LocalDateTime,
    val lastSeenAt: LocalDateTime,
)
