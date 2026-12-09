package org.example.project.features.kassenbuch.domain.models

import kotlinx.datetime.LocalDateTime
import java.math.BigDecimal

/** What a Z-Bon says about the close of the fiscal book: its number, its end and its closing balance (scale 4). */
data class ZBonCloseFacts(
    val zBonId: Long,
    val zbonNummer: Long,
    val endTime: LocalDateTime,
    val closingBalance: BigDecimal,
)
