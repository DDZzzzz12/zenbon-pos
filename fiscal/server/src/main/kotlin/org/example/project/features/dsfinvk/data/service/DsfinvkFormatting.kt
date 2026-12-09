package org.example.project.features.dsfinvk.data.service

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.number
import java.time.format.DateTimeFormatter

/**
 * The DSFinV-K date, time and TSE log-time renderings and the TSE serial hash helper.
 *
 * Split out of [DsfinvkExportServiceImpl]; the members are moved verbatim.
 */
internal object DsfinvkFormatting {
    internal fun formatDate(dateTime: LocalDateTime): String =
        "${dateTime.year}-${dateTime.month.number.toString().padStart(2, '0')}-${dateTime.day.toString().padStart(2, '0')}"

    /**
     * Formats a LocalDateTime for DSFinV-K date-time output.
     */
    internal fun formatDateTime(dateTime: LocalDateTime): String = "${formatDate(dateTime)}T${formatTime(dateTime)}"

    /**
     * Formats a LocalDateTime for DSFinV-K time-only output.
     */
    private fun formatTime(dateTime: LocalDateTime): String =
        "${dateTime.hour.toString().padStart(
            2,
            '0',
        )}:${dateTime.minute.toString().padStart(2, '0')}:${dateTime.second.toString().padStart(2, '0')}"

    /**
     * Renders a TSE log time (epoch seconds) in the DSFinV-K-mandated CSV representation.
     *
     * Anhang E p. 104: `TSE_TA_START`/`TSE_TA_ENDE` „ist nach den Vorgaben nach ISO 8601 im
     * Format ‚YYYY-MM-DDThh:mm:ss.fffZ' darzustellen" — UNCONDITIONALLY (audit H1).
     * `TSE_ZEITFORMAT` in Stamm_TSE documents the TSE's INTERNAL log-time format (what the
     * TAR export carries) and does not change the CSV rendering — it is now read from the
     * per-transaction `logTimeFormat` (m3, V102), falling back to `unixTime` for pre-V102 rows.
     *
     * Preferred input is the TSE hardware's own log time (`tseStartTimestamp`/`tseTimestamp`,
     * epoch seconds); the fallback converts the stored server-clock [LocalDateTime] with the
     * shop `getTimeZone()` — the zone `currentTimeStamp()` wrote it in, so the resulting `Z`
     * instant is truthful (round-3 STAM-2/TSER-10). E.g. `quickSign` combines Start+Finish into
     * one TSE call and has no distinct start log time.
     */
    private val tseLogTimeFormatter =
        java.time.format.DateTimeFormatter
            .ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
            .withZone(java.time.ZoneOffset.UTC)

    internal fun formatTseLogTime(epochSeconds: Long): String = tseLogTimeFormatter.format(java.time.Instant.ofEpochSecond(epochSeconds))

    /**
     * Best-effort SHA-256 hash of a Base64-encoded TSE public key, hex-encoded.
     *
     * DSFinV-K / TR-03153 §7.5 defines `TSE_SERIAL` as a hash of the TSE's public key. The exact
     * byte representation the certified TSE firmware hashes (raw EC point, DER
     * SubjectPublicKeyInfo, the full certificate, …) is not documented anywhere in this codebase,
     * so this is a guard/verification helper, NOT a value we substitute for the vendor-reported
     * `tseSerialNumber`. Returns null if `publicKeyBase64` is null/blank or not valid Base64.
     */
    internal fun deriveTseSerialHashHex(publicKeyBase64: String?): String? {
        if (publicKeyBase64.isNullOrBlank()) return null
        val keyBytes =
            try {
                java.util.Base64
                    .getDecoder()
                    .decode(publicKeyBase64)
            } catch (_: IllegalArgumentException) {
                return null
            }
        return java.security.MessageDigest
            .getInstance("SHA-256")
            .digest(keyBytes)
            .joinToString("") { "%02x".format(it) }
    }
}
