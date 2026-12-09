package org.example.project.features.monthlyclose.domain.repository

import kotlinx.datetime.LocalDateTime

/**
 * Counts Vorgänge (bills, Kassenbuch entries, orders, cancellations) in a window that are marked SIGNED but whose
 * signature came from the in-process simulator (serial "SIM-TSE-001", in any of [SIMULATED_SERIALS]). Never opens a
 * transaction: every call runs in the caller's.
 */
interface SimulatedSignatureRepository {
    /**
     * How many bills (`end_time`), Kassenbuch entries (`created_at`), orders (`order_time`) and cancellations
     * (`created_at`) in [start] (inclusive) to [end] (exclusive) are SIGNED by a TSE transaction whose
     * `tse_serial_number` or `tse_serial_hex` is one of [SIMULATED_SERIALS].
     */
    fun countSimulatedButSigned(
        start: LocalDateTime,
        end: LocalDateTime,
    ): Int

    companion object {
        /** Base64("SIM-TSE-001") — the serial performSimulated returns. */
        const val SIMULATED_SERIAL = "U0lNLVRTRS0wMDE="

        /**
         * Every stored form of the simulator's serial "SIM-TSE-001". Only matching the Base64 form
         * made this check report PASSED on a live database holding 21 simulated signatures: they are
         * persisted hex-encoded (`53494D2D5453452D303031`), and the start operation returns it plain.
         *
         * Matched against BOTH serial columns (V82): a pre-V82 row carries its form only in
         * `tse_serial_number`, and V82 copies exactly these short values across verbatim.
         */
        val SIMULATED_SERIALS = listOf(SIMULATED_SERIAL, "53494D2D5453452D303031", "SIM-TSE-001")
    }
}
