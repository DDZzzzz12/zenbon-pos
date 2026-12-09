package org.example.project.features.issuereport.domain.service

import org.example.project.features.issuereport.domain.models.IssueReportSettings

/**
 * Reads and writes the single `issue_report_settings` row: the single place the problem-report token is
 * sealed and opened, and the owner of the settings transactions. No caller ever handles ciphertext, and no
 * caller ever supplies the key.
 */
interface IssueReportSettingsService {
    /** Never null: the row is created with its defaults on first read if it is missing. */
    suspend fun load(): IssueReportSettings

    /** Replaces the target and the token-source choice; leaves the stored token untouched. */
    suspend fun saveTarget(
        owner: String,
        repo: String,
        apiBaseUrl: String,
        isPublic: Boolean,
        useUpdateToken: Boolean,
    ): IssueReportSettings

    /**
     * Seals [token] with this host's key and stores it. Fails with IllegalArgumentException for a blank
     * token and with IllegalStateException when no key is provisioned, in both cases before writing.
     */
    suspend fun setToken(token: String)

    /** Removes the ciphertext, the nonce and the set time together, so no half-written token can survive. */
    suspend fun clearToken()
}
