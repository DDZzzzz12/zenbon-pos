package org.example.project.features.cardTerminal.domain.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.features.cardTerminal.domain.models.CardSettlementRecord
import org.example.project.features.cardTerminal.domain.models.NewCardSettlement
import org.example.project.features.cardTerminal.domain.models.NewCardSettlementDetail

/**
 * End-of-day card settlements as records. Runs in the caller's transaction and never opens one. An unknown terminal or
 * Z-Bon id is a database foreign-key violation, not a lookup failure.
 */
interface CardSettlementRepository {
    /** The Z-Bon's settlements in id order, each with its details in id order. */
    fun listByZbon(zbonId: Long): List<CardSettlementRecord>

    /** The latest `settlement_time` among the terminal's successful settlements; null when there is none. */
    fun lastSuccessfulSettlementTime(terminalId: Long): LocalDateTime?

    /** Writes the header and [details] in the caller's transaction; returns the stored settlement. */
    fun create(
        new: NewCardSettlement,
        details: List<NewCardSettlementDetail>,
    ): CardSettlementRecord
}
