package org.example.project.features.issuereport.data.service

import org.example.project.core.locks.AccountingLocks
import org.example.project.db.Transactor
import org.example.project.db.WriteLock
import org.example.project.features.issuereport.domain.models.IssueReportSettings
import org.example.project.features.issuereport.domain.models.IssueReportSettingsRow
import org.example.project.features.issuereport.domain.models.IssueReportTargetEdit
import org.example.project.features.issuereport.domain.repository.IssueReportSettingsRepository
import org.example.project.features.issuereport.domain.service.IssueReportSettingsService
import org.example.project.features.update.data.crypto.SealedToken
import org.example.project.features.update.data.crypto.TokenCipher
import org.slf4j.LoggerFactory

/**
 * The single place the problem-report token is sealed and opened, and the owner of the settings
 * transactions. Same shape as `UpdateSettingsServiceImpl`.
 *
 * A fresh install has no `issue_report_settings` row (the migration that seeds it never runs there), so the
 * first caller creates it. [load] reads in a read transaction and opens a write transaction only while the
 * row is missing; every write runs lock-free once the row exists. Creating the row takes
 * [AccountingLocks.ISSUE_REPORT_SETTINGS_ROW] first: two first requests both miss the row, the second waits
 * on the lock, and its insert-if-absent then sees the committed row (READ COMMITTED) instead of failing on
 * the singleton primary key. On SQLite the write transaction already serialises writers.
 *
 * A token this host's key cannot open (a restored backup, a changed `UPDATE_TOKEN_KEY`) reads back as
 * [IssueReportSettings.tokenUndecryptable], never as "no token".
 */
class IssueReportSettingsServiceImpl(
    private val repository: IssueReportSettingsRepository,
    private val cipher: TokenCipher,
    private val tx: Transactor,
    private val writeLock: WriteLock,
) : IssueReportSettingsService {
    override suspend fun load(): IssueReportSettings {
        val row =
            tx.run { repository.loadOrNull() }
                ?: tx.run(write = true) {
                    createRow()
                    repository.load()
                }
        return row.toSettings()
    }

    override suspend fun saveTarget(
        owner: String,
        repo: String,
        apiBaseUrl: String,
        isPublic: Boolean,
        useUpdateToken: Boolean,
    ): IssueReportSettings =
        inRow {
            repository.saveTarget(IssueReportTargetEdit(owner, repo, apiBaseUrl, isPublic, useUpdateToken))
            repository.load()
        }.toSettings()

    override suspend fun setToken(token: String) {
        require(token.isNotBlank()) { "The problem-report token must not be blank." }
        check(cipher.isAvailable) {
            "No update-token key is provisioned on this host; set UPDATE_TOKEN_KEY before storing a token."
        }
        val sealed = cipher.encrypt(token)
        inRow { repository.storeToken(ciphertext = sealed.ciphertextBase64, nonce = sealed.nonceBase64) }
    }

    override suspend fun clearToken() = inRow { repository.clearToken() }

    /** One write transaction running [block] on the row, creating the row first when it is missing. */
    private suspend fun <T> inRow(block: () -> T): T =
        tx.run(write = true) {
            if (repository.loadOrNull() == null) createRow()
            block()
        }

    /** Inside a write transaction: creates the row with its defaults, serialised against other creators. */
    private fun createRow() {
        writeLock.lock(AccountingLocks.ISSUE_REPORT_SETTINGS_ROW)
        repository.insertDefaultsIfAbsent()
    }

    private fun IssueReportSettingsRow.toSettings(): IssueReportSettings {
        val sealed = if (tokenCiphertext != null && tokenNonce != null) SealedToken(tokenCiphertext, tokenNonce) else null
        val token = sealed?.let { cipher.decrypt(it) }
        if (sealed != null && token == null) {
            log.warn(
                "A stored problem-report token exists but this host's key cannot open it; " +
                    "the operator must re-enter it. (Restored backup, or a changed UPDATE_TOKEN_KEY.)",
            )
        }
        return IssueReportSettings(
            owner = owner,
            repo = repo,
            apiBaseUrl = apiBaseUrl,
            isPublic = isPublic,
            token = token,
            tokenUndecryptable = sealed != null && token == null,
            tokenSetAt = tokenSetAt,
            useUpdateToken = useUpdateToken,
        )
    }

    private companion object {
        private val log = LoggerFactory.getLogger(IssueReportSettingsServiceImpl::class.java)
    }
}
