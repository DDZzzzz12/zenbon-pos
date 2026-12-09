package org.example.project.features.issuereport.domain.models

/** The operator-editable part of the problem-report settings: the target and the token-source choice. */
data class IssueReportTargetEdit(
    val owner: String,
    val repo: String,
    val apiBaseUrl: String,
    val isPublic: Boolean,
    val useUpdateToken: Boolean,
)
