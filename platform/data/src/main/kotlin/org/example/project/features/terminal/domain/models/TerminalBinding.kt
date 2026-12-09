package org.example.project.features.terminal.domain.models

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.terminal.ClientKind

/**
 * What pairing binds to a terminal (`TerminalRepository.bindDevice`): the device, the hardware it
 * announces (null leaves the stored value), the hash of the device token issued with its expiry, and the
 * client kind it paired from.
 */
data class TerminalBinding(
    val deviceId: String,
    val model: String?,
    val brand: String?,
    val serialNr: String?,
    val swVersion: String?,
    val deviceTokenHash: String,
    val tokenExpiresAt: LocalDateTime,
    val clientKind: ClientKind,
)
