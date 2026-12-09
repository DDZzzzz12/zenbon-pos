package org.example.project.features.terminal

import kotlinx.datetime.LocalDateTime
import org.example.project.features.terminal.domain.models.TerminalRecord

/** A bound, active, fiscal, TSE-registered [TerminalRecord] for tests that need one without a database. */
fun terminalRecord(
    clientId: String = "TER-001",
    isActive: Boolean = true,
    fiscal: Boolean = true,
    tseClientRegistered: Boolean = true,
): TerminalRecord {
    val at = LocalDateTime(2026, 11, 5, 12, 0, 0, 0)
    return TerminalRecord(
        id = 1L,
        deviceId = "device-1",
        clientId = clientId,
        name = clientId,
        terminalBrand = null,
        terminalModel = null,
        terminalSerialNr = null,
        terminalSwBrand = "POS-KMP",
        terminalSwVersion = null,
        isActive = isActive,
        tseClientRegistered = tseClientRegistered,
        role = "CASHIER",
        clientKind = "NATIVE",
        fiscal = fiscal,
        deviceTokenHash = null,
        deviceTokenExpiresAt = null,
        boundAt = null,
        location = null,
        displayConfig = null,
        shopInfoId = null,
        registeredAt = at,
        lastSeenAt = at,
    )
}
