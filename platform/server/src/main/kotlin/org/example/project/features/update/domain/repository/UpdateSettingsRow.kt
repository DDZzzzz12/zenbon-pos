package org.example.project.features.update.domain.repository

import java.time.Instant

/**
 * The stored `update_settings` row as it is in the database: the channel as text and the token still
 * sealed. Only `UpdateSettingsServiceImpl` turns it into `UpdateSettings` (channel parsed, token opened).
 */
data class UpdateSettingsRow(
    val channel: String,
    val apiBaseUrl: String,
    val autoApply: Boolean,
    /** Base64 AES-256-GCM ciphertext; always present or absent together with [tokenNonce]. */
    val tokenCiphertext: String?,
    val tokenNonce: String?,
    val tokenSetAt: Instant?,
    val lastCheckedAt: Instant?,
    val lastCheckOutcome: String?,
    val lastBlockedReason: String?,
    val availableVersion: String?,
    val availableNotes: String?,
    val availableAssetId: Long?,
    val stagedPath: String?,
    val updatedAt: Instant,
)
