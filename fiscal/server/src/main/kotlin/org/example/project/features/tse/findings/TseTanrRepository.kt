package org.example.project.features.tse.findings

import org.example.project.db.DatabaseEngine
import org.example.project.fiscal.db.FiscalDatabases
import org.example.project.fiscal.db.SelectNormalTanrs
import org.example.project.utils.formatter.TseSerialFormat

/**
 * Every NORMAL-mode TANR the POS recorded, keyed by hex serial, on any [DatabaseEngine]. A row's serial is
 * `tse_serial_hex`, else the normalised `tse_serial_number`, upper-cased; a row with neither is dropped.
 * Never opens a transaction: every call needs an ambient one.
 */
class TseTanrRepository(
    engine: DatabaseEngine,
) {
    private val queries = FiscalDatabases.create(engine.driver).tseTanrQueries

    fun rows(): List<TanrRow> = queries.selectNormalTanrs().executeAsList().mapNotNull { it.toRow() }

    fun knownTanrsBySerial(): Map<String, Set<Long>> = rows().bySerial()

    private fun SelectNormalTanrs.toRow(): TanrRow? {
        val serial = tse_serial_hex ?: TseSerialFormat.normalizeToHex(tse_serial_number)
        val tanr = transaction_number
        if (serial.isNullOrBlank() || tanr == null) return null
        return TanrRow(serial.uppercase(), tanr, start_time, client_id)
    }

    companion object {
        /** [rows] as TANR sets keyed by hex serial — the shape [knownTanrsBySerial] returns. */
        fun List<TanrRow>.bySerial(): Map<String, Set<Long>> = groupBy({ it.serialHex }, { it.tanr }).mapValues { it.value.toSet() }
    }
}
