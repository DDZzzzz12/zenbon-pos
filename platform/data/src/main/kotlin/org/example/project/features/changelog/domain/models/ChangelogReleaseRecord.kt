package org.example.project.features.changelog.domain.models

import kotlinx.datetime.LocalDateTime

/** One row of `changelog_release`. Read-only from application code; only release-marker migrations write it. */
data class ChangelogReleaseRecord(
    val releaseVersion: String,
    val releaseDate: LocalDateTime,
    val titleEn: String,
    val titleDe: String,
    val titleZh: String,
    val summaryEn: String,
    val summaryDe: String,
    val summaryZh: String,
    val highlightsEn: List<String>,
    val highlightsDe: List<String>,
    val highlightsZh: List<String>,
    val knownIssuesEn: List<String>,
    val knownIssuesDe: List<String>,
    val knownIssuesZh: List<String>,
    val appliedAt: LocalDateTime,
    val appliedBy: String,
    val createdAt: LocalDateTime,
)
