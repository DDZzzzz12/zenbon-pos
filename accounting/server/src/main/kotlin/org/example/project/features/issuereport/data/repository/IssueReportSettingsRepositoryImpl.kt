package org.example.project.features.issuereport.data.repository

import org.example.project.accounting.db.AccountingDatabases
import org.example.project.db.DatabaseEngine
import org.example.project.features.issuereport.domain.models.IssueReportSettingsRow
import org.example.project.features.issuereport.domain.models.IssueReportTargetEdit
import org.example.project.features.issuereport.domain.repository.IssueReportSettingsRepository
import java.time.Instant
import kotlin.time.toJavaInstant
import kotlin.time.toKotlinInstant
import kotlin.time.Instant as KotlinInstant

/**
 * [IssueReportSettingsRepository] on any [DatabaseEngine] (SQLite or PostgreSQL). Plain data access: never
 * opens a transaction and never touches a plaintext token. [clock] stamps `updated_at` and `token_set_at`.
 */
class IssueReportSettingsRepositoryImpl(
    private val engine: DatabaseEngine,
    private val clock: () -> Instant,
) : IssueReportSettingsRepository {
    private val queries = AccountingDatabases.create(engine.driver).issueReportSettingsQueries

    override fun loadOrNull(): IssueReportSettingsRow? = queries.selectSingleton(mapper = ::toRow).executeAsOneOrNull()

    override fun insertDefaultsIfAbsent() {
        queries.insertDefaultsIfAbsent()
    }

    override fun load(): IssueReportSettingsRow = queries.selectSingleton(mapper = ::toRow).executeAsOne()

    override fun saveTarget(edit: IssueReportTargetEdit) {
        queries.updateTarget(
            owner = edit.owner,
            repo = edit.repo,
            apiBaseUrl = edit.apiBaseUrl,
            isPublic = edit.isPublic,
            useUpdateToken = edit.useUpdateToken,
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

    private fun now(): KotlinInstant = clock().toKotlinInstant()

    @Suppress("LongParameterList")
    private fun toRow(
        owner: String?,
        repo: String?,
        apiBaseUrl: String,
        isPublic: Boolean?,
        useUpdateToken: Boolean,
        tokenCiphertext: String?,
        tokenNonce: String?,
        tokenSetAt: KotlinInstant?,
        updatedAt: KotlinInstant,
    ) = IssueReportSettingsRow(
        owner = owner,
        repo = repo,
        apiBaseUrl = apiBaseUrl,
        isPublic = isPublic,
        useUpdateToken = useUpdateToken,
        tokenCiphertext = tokenCiphertext,
        tokenNonce = tokenNonce,
        tokenSetAt = tokenSetAt?.toJavaInstant(),
        updatedAt = updatedAt.toJavaInstant(),
    )
}
