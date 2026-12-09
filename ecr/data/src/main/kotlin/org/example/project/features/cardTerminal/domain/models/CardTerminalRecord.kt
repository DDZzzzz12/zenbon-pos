package org.example.project.features.cardTerminal.domain.models

import kotlinx.datetime.LocalDateTime

/** One `card_terminal` row. [isConnected] and [isBusy] are runtime state, reset on every server start. */
data class CardTerminalRecord(
    val id: Long,
    val name: String,
    val host: String,
    val port: Int,
    val password: String,
    val terminalId: String?,
    val softwareVersion: String?,
    val isActive: Boolean,
    val isConnected: Boolean,
    val isBusy: Boolean,
    val shopInfoId: Long,
    val createdAt: LocalDateTime,
    val updatedAt: LocalDateTime,
)
