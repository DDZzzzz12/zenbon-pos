package org.example.project.features.kassenbuch.domain.models

import java.math.BigDecimal

/** The Kassenbuch entry that links document [linkedDocumentId], as the document views summarise it. */
data class KassenbuchLinkSummaryRecord(
    val headerId: Long,
    val linkedDocumentId: Long,
    val belegNr: String,
    val belegtext: String,
    val belegDatum: String,
    val totalAmount: BigDecimal,
)
