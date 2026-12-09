package org.example.project.features.tse.data.service

import org.example.project.core.domain.enums.tse.TseEntityType

/** The Vorgang a live signing was for, as [LiveSignLostReplyAudit] records it: what, which one, by which client and process type. */
data class LostReplyVorgang(
    val entityType: TseEntityType,
    val referenceId: String,
    val clientId: String,
    val processType: String,
)
