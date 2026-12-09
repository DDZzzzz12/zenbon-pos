package org.example.project.features.update.data.service

import org.example.project.core.locks.PlatformLocks
import org.example.project.db.Transactor
import org.example.project.db.WriteLock
import org.example.project.features.update.data.crypto.SealedToken
import org.example.project.features.update.data.crypto.TokenCipher
import org.example.project.features.update.domain.models.UpdateChannel
import org.example.project.features.update.domain.models.UpdateCheckOutcome
import org.example.project.features.update.domain.models.UpdateSettings
import org.example.project.features.update.domain.models.UpdateSettingsEdit
import org.example.project.features.update.domain.repository.UpdateSettingsRepository
import org.example.project.features.update.domain.repository.UpdateSettingsRow
import org.example.project.features.update.domain.service.UpdateSettingsService
import org.slf4j.LoggerFactory

/**
 * The single place the update token is sealed and opened, and the owner of the settings transactions.
 *
 * A fresh install has no `update_settings` row (the migration that seeds it never runs there), so the
 * first caller creates it. [load] reads in a read transaction and opens a write transaction only while
 * the row is missing; every write runs lock-free once the row exists. Creating the row takes
 * [PlatformLocks.UPDATE_SETTINGS_ROW] first: two first requests both miss the row, the second waits on the
 * lock, and its insert-if-absent then sees the committed row (READ COMMITTED) instead of failing on the
 * singleton primary key. On SQLite the write transaction already serialises writers.
 *
 * The key comes from the host, the ciphertext from the database, so a database restored onto a
 * different machine holds a token nothing here can read. That is expected, not exceptional --
 * `decrypt` returns null instead of throwing -- but it must never be mistaken for "no token was
 * ever set": the operator has to be told to re-enter it. Hence [UpdateSettings.tokenUndecryptable],
 * which is true exactly when ciphertext is present and did not open.
 */
class UpdateSettingsServiceImpl(
    private val repository: UpdateSettingsRepository,
    private val cipher: TokenCipher,
    private val tx: Transactor,
    private val writeLock: WriteLock,
) : UpdateSettingsService {
    override suspend fun load(): UpdateSettings {
        val row =
            tx.run { repository.loadOrNull() }
                ?: tx.run(write = true) {
                    createRow()
                    repository.load()
                }
        return row.toSettings()
    }

    override suspend fun save(edit: UpdateSettingsEdit): UpdateSettings =
        inRow {
            repository.saveEdit(edit)
            repository.load()
        }.toSettings()

    override suspend fun setToken(token: String) {
        require(token.isNotBlank()) { "The update token must not be blank." }
        check(cipher.isAvailable) {
            "No update-token key is provisioned on this host; set UPDATE_TOKEN_KEY before storing a token."
        }
        val sealed = cipher.encrypt(token)
        inRow { repository.storeToken(ciphertext = sealed.ciphertextBase64, nonce = sealed.nonceBase64) }
    }

    override suspend fun clearToken() = inRow { repository.clearToken() }

    override suspend fun recordCheck(outcome: UpdateCheckOutcome) = inRow { repository.recordCheck(outcome) }

    override suspend fun setStagedPath(path: String?) = inRow { repository.setStagedPath(path) }

    /** One write transaction running [block] on the row, creating the row first when it is missing. */
    private suspend fun <T> inRow(block: () -> T): T =
        tx.run(write = true) {
            if (repository.loadOrNull() == null) createRow()
            block()
        }

    /** Inside a write transaction: creates the row with its defaults, serialised against other creators. */
    private fun createRow() {
        writeLock.lock(PlatformLocks.UPDATE_SETTINGS_ROW)
        repository.insertDefaultsIfAbsent()
    }

    private fun UpdateSettingsRow.toSettings(): UpdateSettings {
        val sealed = if (tokenCiphertext != null && tokenNonce != null) SealedToken(tokenCiphertext, tokenNonce) else null
        val token = sealed?.let { cipher.decrypt(it) }
        if (sealed != null && token == null) {
            log.warn(
                "A stored update token exists but this host's key cannot open it; " +
                    "the operator must re-enter it. (Restored backup, or a changed UPDATE_TOKEN_KEY.)",
            )
        }
        return UpdateSettings(
            channel = parseChannel(channel),
            apiBaseUrl = apiBaseUrl,
            autoApply = autoApply,
            token = token,
            tokenUndecryptable = sealed != null && token == null,
            tokenSetAt = tokenSetAt,
            lastCheckedAt = lastCheckedAt,
            lastCheckOutcome = lastCheckOutcome,
            lastBlockedReason = lastBlockedReason,
            availableVersion = availableVersion,
            availableNotes = availableNotes,
            availableAssetId = availableAssetId,
            stagedPath = stagedPath,
        )
    }

    /**
     * A value outside the enum can only come from a hand-edited database (the CHECK constraint
     * blocks every other route), and the update checker refusing to boot over it would be worse
     * than falling back to the safe public channel.
     */
    private fun parseChannel(stored: String): UpdateChannel =
        UpdateChannel.entries.firstOrNull { it.name == stored }
            ?: UpdateChannel.PUBLIC.also { log.warn("Unknown update channel '$stored' stored; falling back to PUBLIC.") }

    private companion object {
        private val log = LoggerFactory.getLogger(UpdateSettingsServiceImpl::class.java)
    }
}
