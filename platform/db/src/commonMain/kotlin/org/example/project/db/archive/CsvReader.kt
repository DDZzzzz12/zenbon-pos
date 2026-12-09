package org.example.project.db.archive

/**
 * Reads Postgres `FORMAT csv` text record by record. A character state machine, never a line split: a quoted
 * value may hold commas, doubled quotes, CR and LF. An unquoted empty field is NULL, a quoted empty one `""`.
 * A record ends at LF or CRLF; a trailing line end does not start an empty record.
 */
class CsvReader(
    private val input: CharIterator,
) : Iterator<List<String?>> {
    private var pushedBack: Char? = null
    private var next: List<String?>? = null
    private var done = false

    override fun hasNext(): Boolean {
        if (next == null && !done) next = readRecord()
        return next != null
    }

    override fun next(): List<String?> {
        if (!hasNext()) throw NoSuchElementException()
        return next!!.also { next = null }
    }

    private fun read(): Char? {
        pushedBack?.let {
            pushedBack = null
            return it
        }
        return if (input.hasNext()) input.nextChar() else null
    }

    private fun readRecord(): List<String?>? {
        var c = read()
        if (c == null) {
            done = true
            return null
        }
        val fields = mutableListOf<String?>()
        while (true) {
            val value: String?
            if (c == '"') {
                value = readQuoted()
                c = read()
            } else {
                val sb = StringBuilder()
                while (c != null && c != ',' && c != '\n' && c != '\r') {
                    sb.append(c)
                    c = read()
                }
                value = if (sb.isEmpty()) null else sb.toString()
            }
            fields += value
            when (c) {
                ',' -> c = read()
                '\r' -> {
                    val lf = read()
                    if (lf != '\n' && lf != null) pushedBack = lf
                    return fields
                }
                '\n', null -> {
                    if (c == null) done = true
                    return fields
                }
                else -> throw IllegalArgumentException("CSV: unexpected '$c' after a quoted value")
            }
        }
    }

    private fun readQuoted(): String {
        val sb = StringBuilder()
        while (true) {
            val c = read() ?: throw IllegalArgumentException("CSV: unterminated quoted value")
            if (c == '"') {
                val after = read()
                if (after == '"') {
                    sb.append('"')
                } else {
                    if (after != null) pushedBack = after
                    return sb.toString()
                }
            } else {
                sb.append(c)
            }
        }
    }
}
