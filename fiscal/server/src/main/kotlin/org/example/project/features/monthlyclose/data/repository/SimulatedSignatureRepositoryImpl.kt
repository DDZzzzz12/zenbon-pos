package org.example.project.features.monthlyclose.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.features.monthlyclose.domain.repository.SimulatedSignatureRepository
import org.example.project.features.monthlyclose.domain.repository.SimulatedSignatureRepository.Companion.SIMULATED_SERIALS
import org.example.project.fiscal.db.FiscalDatabases

/**
 * [SimulatedSignatureRepository] on any [DatabaseEngine] (SQLite or PostgreSQL): four counts of
 * `SimulatedSignature.sq`, one per kind of Vorgang, summed. Never opens a transaction.
 */
class SimulatedSignatureRepositoryImpl(
    engine: DatabaseEngine,
) : SimulatedSignatureRepository {
    private val queries = FiscalDatabases.create(engine.driver).simulatedSignatureQueries

    override fun countSimulatedButSigned(
        start: LocalDateTime,
        end: LocalDateTime,
    ): Int {
        val bills = queries.countBills(start, end, SIMULATED_SERIALS).executeAsOne()
        val entries = queries.countKassenbuchEntries(start, end, SIMULATED_SERIALS).executeAsOne()
        // Orders (Bestellung-V1) and cancellations are signed Vorgänge too; a live database held 6
        // simulated order signatures that a bills-and-Kassenbuch-only count missed.
        val orders = queries.countOrders(start, end, SIMULATED_SERIALS).executeAsOne()
        val cancellations = queries.countCancellations(start, end, SIMULATED_SERIALS).executeAsOne()
        return (bills + entries + orders + cancellations).toInt()
    }
}
