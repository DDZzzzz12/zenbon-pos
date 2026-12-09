package org.example.project.db.archive

/**
 * Writes rows the way Postgres `COPY … (FORMAT csv)` does, byte for byte: comma-separated, `\n` line ends, a NULL
 * as an unquoted empty field, and a value quoted (with `"` doubled) exactly when Postgres quotes it — when it is
 * empty, contains a comma, quote, CR or LF, or is `\.`.
 */
class CsvWriter(
    private val out: (String) -> Unit,
) {
    fun row(values: List<String?>) {
        val line = StringBuilder()
        values.forEachIndexed { i, value ->
            if (i > 0) line.append(',')
            if (value != null) line.append(field(value))
        }
        line.append('\n')
        out(line.toString())
    }

    private fun field(value: String): String = if (needsQuotes(value)) "\"" + value.replace("\"", "\"\"") + "\"" else value

    private fun needsQuotes(value: String): Boolean = value.isEmpty() || value == "\\." || value.any { it == ',' || it == '"' || it == '\n' || it == '\r' }
}
