package org.example.project.features.terminal.domain.models

import kotlinx.datetime.LocalDateTime

/** A `terminal_pairing_codes` row as plain data: what the pairing-code repository returns. */
data class TerminalPairingCodeRecord(
    val id: Long,
    val terminalId: Long,
    val code: String,
    val expiresAt: LocalDateTime,
    val consumedAt: LocalDateTime?,
    val adminSessionEpoch: Long?,
    val registerTseClient: Boolean,
    val createdAt: LocalDateTime,
)
