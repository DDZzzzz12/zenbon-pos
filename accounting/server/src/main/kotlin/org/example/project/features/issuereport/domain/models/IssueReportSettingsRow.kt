package org.example.project.features.issuereport.domain.models

import java.time.Instant

/**
 * The stored `issue_report_settings` row as it is in the database, the token still sealed. Only
 * `IssueReportSettingsServiceImpl` turns it into [IssueReportSettings] (token opened).
 */
data class IssueReportSettingsRow(
    val owner: String?,
    val repo: String?,
    val apiBaseUrl: String,
    val isPublic: Boolean?,
    val useUpdateToken: Boolean,
    /** Base64 AES-256-GCM ciphertext; always present or absent together with [tokenNonce]. */
    val tokenCiphertext: String?,
    val tokenNonce: String?,
    val tokenSetAt: Instant?,
    val updatedAt: Instant,
) {
    /** A data-class dump would print the sealed token; this one says only whether there is one. */
    override fun toString(): String =
        "IssueReportSettingsRow(owner=$owner, repo=$repo, apiBaseUrl=$apiBaseUrl, isPublic=$isPublic, " +
            "useUpdateToken=$useUpdateToken, tokenCiphertext=${mask(tokenCiphertext)}, tokenNonce=${mask(tokenNonce)}, " +
            "tokenSetAt=$tokenSetAt, updatedAt=$updatedAt)"

    private fun mask(value: String?): String = if (value != null) "***" else "null"
}
