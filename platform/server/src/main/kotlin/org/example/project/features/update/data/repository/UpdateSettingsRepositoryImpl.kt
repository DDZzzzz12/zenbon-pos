package org.example.project.features.update.data.repository

import org.example.project.db.DatabaseEngine
import org.example.project.features.update.domain.models.UpdateCheckOutcome
import org.example.project.features.update.domain.models.UpdateSettingsEdit
import org.example.project.features.update.domain.repository.UpdateSettingsRepository
import org.example.project.features.update.domain.repository.UpdateSettingsRow
import org.example.project.platform.db.PlatformDatabases
import java.time.Instant
import kotlin.time.toJavaInstant
import kotlin.time.toKotlinInstant
import kotlin.time.Instant as KotlinInstant

/**
 * [UpdateSettingsRepository] on any [DatabaseEngine] (SQLite or PostgreSQL). Plain data access: never
 * opens a transaction and never touches a plaintext token. [clock] stamps `updated_at` and `token_set_at`.
 */
class UpdateSettingsRepositoryImpl(
    private val engine: DatabaseEngine,
    private val clock: () -> Instant,
) : UpdateSettingsRepository {
    private val queries = PlatformDatabases.create(engine.driver).updateSettingsQueries

    override fun loadOrNull(): UpdateSettingsRow? = queries.selectSingleton(mapper = ::toRow).executeAsOneOrNull()

    override fun insertDefaultsIfAbsent() {
        queries.insertDefaultsIfAbsent()
    }

    override fun load(): UpdateSettingsRow = queries.selectSingleton(mapper = ::toRow).executeAsOne()

    override fun saveEdit(edit: UpdateSettingsEdit) {
        queries.updateEdit(
            channel = edit.channel.name,
            apiBaseUrl = edit.apiBaseUrl,
            autoApply = edit.autoApply,
            updatedAt = now(),
        )
    }

    override fun storeToken(
        ciphertext: String,
        nonce: String,
    ) {
        val now = now()
        queries.updateToken(ciphertext = ciphertext, nonce = nonce, setAt = now, updatedAt = now)
    }

    override fun clearToken() {
        queries.clearToken(updatedAt = now())
    }

    override fun recordCheck(outcome: UpdateCheckOutcome) {
        queries.updateCheck(
            checkedAt = outcome.checkedAt.toKotlinInstant(),
            outcome = outcome.outcome,
            blockedReason = outcome.blockedReason,
            availableVersion = outcome.availableVersion,
            availableNotes = outcome.availableNotes,
            availableAssetId = outcome.availableAssetId,
            updatedAt = now(),
        )
    }

    override fun setStagedPath(path: String?) {
        queries.updateStagedPath(stagedPath = path, updatedAt = now())
    }

    private fun now(): KotlinInstant = clock().toKotlinInstant()

    @Suppress("LongParameterList")
    private fun toRow(
        channel: String,
        apiBaseUrl: String,
        autoApply: Boolean,
        tokenCiphertext: String?,
        tokenNonce: String?,
        tokenSetAt: KotlinInstant?,
        lastCheckedAt: KotlinInstant?,
        lastCheckOutcome: String?,
        lastBlockedReason: String?,
        availableVersion: String?,
        availableNotes: String?,
        availableAssetId: Long?,
        stagedPath: String?,
        updatedAt: KotlinInstant,
    ) = UpdateSettingsRow(
        channel = channel,
        apiBaseUrl = apiBaseUrl,
        autoApply = autoApply,
        tokenCiphertext = tokenCiphertext,
        tokenNonce = tokenNonce,
        tokenSetAt = tokenSetAt?.toJavaInstant(),
        lastCheckedAt = lastCheckedAt?.toJavaInstant(),
        lastCheckOutcome = lastCheckOutcome,
        lastBlockedReason = lastBlockedReason,
        availableVersion = availableVersion,
        availableNotes = availableNotes,
        availableAssetId = availableAssetId,
        stagedPath = stagedPath,
        updatedAt = updatedAt.toJavaInstant(),
    )
}
