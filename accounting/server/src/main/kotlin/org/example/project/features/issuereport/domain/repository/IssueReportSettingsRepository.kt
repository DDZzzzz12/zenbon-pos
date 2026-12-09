package org.example.project.features.issuereport.domain.repository

import org.example.project.features.issuereport.domain.models.IssueReportSettingsRow
import org.example.project.features.issuereport.domain.models.IssueReportTargetEdit

/**
 * Plain data access to the single `issue_report_settings` row. Every method runs inside the caller's
 * transaction (`IssueReportSettingsServiceImpl` opens it) and never opens one itself.
 *
 * The repository never sees a plaintext token: it stores and returns the ciphertext and nonce the
 * service sealed. Every write method expects the row to exist; a write on a missing row changes nothing.
 * A fresh install has no row: the service creates it with [insertDefaultsIfAbsent] under its row lock.
 */
interface IssueReportSettingsRepository {
    /** The stored row, or null on a fresh install that has none yet. */
    fun loadOrNull(): IssueReportSettingsRow?

    /**
     * Inserts the row with its column defaults unless it is visible already. Not safe on its own against a
     * concurrent creator (both may miss the row and the second then fails on the primary key): the caller
     * serialises creators with a lock taken before this call.
     */
    fun insertDefaultsIfAbsent()

    /** The stored row; fails when there is none. */
    fun load(): IssueReportSettingsRow

    /** Replaces the target and the token-source choice; leaves the stored token untouched. */
    fun saveTarget(edit: IssueReportTargetEdit)

    /** Stores an already-sealed token together with its nonce and the time it was set. */
    fun storeToken(
        ciphertext: String,
        nonce: String,
    )

    /** Removes the ciphertext, the nonce and the set time together. */
    fun clearToken()
}
