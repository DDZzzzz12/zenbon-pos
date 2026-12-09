package org.example.project.db.archive

import org.example.project.db.adapters.InstantTextAdapter
import org.example.project.db.adapters.LocalDateTimeTextAdapter
import org.example.project.money.Decimal

/**
 * The one spelling every archive value has (spec §7), and the conversion into it from either engine's text —
 * including what a Postgres `COPY` wrote before step 3 (`t`/`f`, a space-separated timestamp with trimmed
 * fractions, a `timestamptz` with a `+01` offset). The canonical forms are exactly what the `:platform-db` column
 * adapters store on SQLite. NULL stays NULL; a value that does not parse for its family throws.
 */
object CanonicalValues {
    fun canonical(
        family: ColumnFamily,
        scale: Int?,
        raw: String?,
    ): String? {
        if (raw == null) return null
        return when (family) {
            ColumnFamily.TEXT, ColumnFamily.JSON -> raw
            ColumnFamily.INTEGER -> raw.toLong().toString()
            ColumnFamily.DECIMAL -> decimal(raw, requireNotNull(scale) { "DECIMAL needs a scale" })
            ColumnFamily.BOOLEAN -> boolean(raw)
            ColumnFamily.TIMESTAMP -> LocalDateTimeTextAdapter.encode(LocalDateTimeTextAdapter.decode(raw))
            ColumnFamily.TIMESTAMPTZ -> InstantTextAdapter.encode(InstantTextAdapter.decode(raw))
            ColumnFamily.DATE ->
                kotlinx.datetime.LocalDate
                    .parse(raw)
                    .toString()
            ColumnFamily.TIME -> time(raw)
            ColumnFamily.UUID -> raw.lowercase()
            ColumnFamily.REAL -> real(raw.toDouble())
            ColumnFamily.BINARY -> binary(raw)
        }
    }

    /** Canonical text of a REAL read as a number: the shortest round-trip decimal, no exponent, no trailing `.0`. */
    fun real(value: Double): String {
        require(value.isFinite()) { "REAL $value is not finite" }
        return plain(value.toString())
    }

    private fun decimal(
        raw: String,
        scale: Int,
    ): String {
        val parsed = Decimal.parse(raw)
        require(parsed.scale <= scale) { "Decimal '$raw' has more than $scale fraction digits" }
        return parsed.setScale(scale).toPlainString()
    }

    private fun boolean(raw: String): String =
        when (raw.lowercase()) {
            "t", "true", "1" -> "true"
            "f", "false", "0" -> "false"
            else -> throw IllegalArgumentException("not a boolean: '$raw'")
        }

    private fun time(raw: String): String {
        val parsed = kotlinx.datetime.LocalTime.parse(raw)
        require(parsed.nanosecond == 0) { "TIME '$raw' carries a fraction" }
        return "${parsed.hour.pad2()}:${parsed.minute.pad2()}:${parsed.second.pad2()}"
    }

    private fun binary(raw: String): String {
        require(raw.startsWith("\\x")) { "binary '$raw' is not \\x hex" }
        val hex = raw.substring(2).lowercase()
        require(hex.length % 2 == 0 && hex.all { it in '0'..'9' || it in 'a'..'f' }) { "binary '$raw' is not \\x hex" }
        return "\\x$hex"
    }

    private fun Int.pad2(): String = toString().padStart(2, '0')

    /** `1.5E-5` → `0.000015`, `100.0` → `100`, `-2.5` → `-2.5`. */
    private fun plain(text: String): String {
        val negative = text.startsWith('-')
        val unsigned = text.removePrefix("-")
        val mantissa = unsigned.substringBefore('E').substringBefore('e')
        val exponent = unsigned.substringAfter('E', unsigned.substringAfter('e', "0")).toInt()
        val intPart = mantissa.substringBefore('.')
        val fracPart = mantissa.substringAfter('.', "")
        val digits = intPart + fracPart
        val point = intPart.length + exponent
        val whole: String
        val fraction: String
        when {
            point <= 0 -> {
                whole = "0"
                fraction = "0".repeat(-point) + digits
            }
            point >= digits.length -> {
                whole = digits + "0".repeat(point - digits.length)
                fraction = ""
            }
            else -> {
                whole = digits.substring(0, point)
                fraction = digits.substring(point)
            }
        }
        val w = whole.trimStart('0').ifEmpty { "0" }
        val f = fraction.trimEnd('0')
        val body = if (f.isEmpty()) w else "$w.$f"
        return if (negative && body != "0") "-$body" else body
    }
}
