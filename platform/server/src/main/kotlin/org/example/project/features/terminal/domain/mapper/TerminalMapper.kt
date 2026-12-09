package org.example.project.features.terminal.domain.mapper

import org.example.project.core.domain.dto.terminal.TerminalDto
import org.example.project.features.terminal.domain.models.TerminalRecord

/**
 * Extension function to convert a terminal record to TerminalResponseDto.
 */
fun TerminalRecord.toResponseDto(pairingCodeExpiresAt: String? = null): TerminalDto.TerminalResponseDto =
    TerminalDto.TerminalResponseDto(
        id = this.id,
        deviceId = this.deviceId ?: "",
        terminalId = this.clientId,
        terminalBrand = this.terminalBrand,
        terminalModel = this.terminalModel,
        terminalSerialNr = this.terminalSerialNr,
        terminalSwBrand = this.terminalSwBrand,
        terminalSwVersion = this.terminalSwVersion,
        isActive = this.isActive,
        tseClientRegistered = this.tseClientRegistered,
        registeredAt = this.registeredAt.toString(),
        lastSeenAt = this.lastSeenAt.toString(),
        role = this.role,
        fiscal = this.fiscal,
        name = this.name,
        location = this.location,
        pairingCodeExpiresAt = pairingCodeExpiresAt,
        clientKind = this.clientKind,
    )

/**
 * Extension function to convert a terminal record to TerminalSummaryDto.
 */
fun TerminalRecord.toSummaryDto(pairingCodeExpiresAt: String? = null): TerminalDto.TerminalSummaryDto =
    TerminalDto.TerminalSummaryDto(
        id = this.id,
        terminalId = this.clientId,
        terminalBrand = this.terminalBrand,
        terminalModel = this.terminalModel,
        isActive = this.isActive,
        tseClientRegistered = this.tseClientRegistered,
        lastSeenAt = this.lastSeenAt.toString(),
        role = this.role,
        fiscal = this.fiscal,
        name = this.name,
        location = this.location,
        pairingCodeExpiresAt = pairingCodeExpiresAt,
        clientKind = this.clientKind,
        bound = this.deviceId != null,
    )
