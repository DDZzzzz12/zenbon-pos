package org.example.project.db.testing

/**
 * Table and column names of the fresh-install PostgreSQL schema, read from its snapshot
 * `db/baseline/postgres-baseline.schema.txt` (one `column <table>.<name> …` line per column).
 *
 * This is the source the server itself trusts for the schema, so tests that need schema **metadata** (does this table
 * exist, which columns does it declare) read it here instead of from table objects. No database is started.
 *
 * The resource belongs to `:platform-server` main; it is read through the class loader, so a module using this helper
 * needs it on its test runtime classpath, not a compile dependency on `:platform-server`.
 */
object BaselineColumns {
    /** Classpath location of the schema snapshot. */
    const val RESOURCE: String = "db/baseline/postgres-baseline.schema.txt"

    private const val COLUMN_PREFIX = "column "

    private const val NUMERIC_TYPE = "numeric"

    private val columnsByTable: Map<String, List<String>> by lazy { parse(snapshotText()) }

    private val numericScalesByColumn: Map<String, Int> by lazy { parseNumericScales(snapshotText()) }

    /** Every table of the schema. */
    fun tables(): Set<String> = columnsByTable.keys

    /** The columns of [table], in the snapshot's (alphabetical) order. Fails, naming [table], if it is not in the schema. */
    fun columnsOf(table: String): List<String> = requireNotNull(columnsByTable[table]) { "table '$table' is not in the baseline schema ($RESOURCE)" }

    /**
     * The scale (the snapshot's `digits=`) of every `numeric` column, keyed `"table.column"`. Tests compare the
     * hand-kept SQLite decimal scale maps with it, so the scale a SQLite adapter rounds to is production's.
     */
    fun numericScales(): Map<String, Int> = numericScalesByColumn

    private fun snapshotText(): String =
        checkNotNull(BaselineColumns::class.java.classLoader.getResourceAsStream(RESOURCE)) { "$RESOURCE is not on the classpath" }
            .use { it.readBytes().decodeToString() }

    private fun parse(text: String): Map<String, List<String>> {
        val columns = linkedMapOf<String, MutableList<String>>()
        text.lineSequence().filter { it.startsWith(COLUMN_PREFIX) }.forEach { line ->
            val qualified = line.removePrefix(COLUMN_PREFIX).substringBefore(' ')
            columns.getOrPut(qualified.substringBefore('.')) { mutableListOf() } += qualified.substringAfter('.')
        }
        check(columns.isNotEmpty()) { "$RESOURCE has no '$COLUMN_PREFIX' lines" }
        return columns
    }

    private fun parseNumericScales(text: String): Map<String, Int> {
        val scales = linkedMapOf<String, Int>()
        text.lineSequence().filter { it.startsWith(COLUMN_PREFIX) }.forEach { line ->
            val fields = line.removePrefix(COLUMN_PREFIX).split(' ')
            val attributes = fields.drop(1).takeWhile { !it.startsWith("default=") }.associate { it.substringBefore('=') to it.substringAfter('=') }
            if (attributes["type"] == NUMERIC_TYPE) {
                scales[fields.first()] = checkNotNull(attributes["digits"]?.toIntOrNull()) { "no digits= on numeric column: $line" }
            }
        }
        check(scales.isNotEmpty()) { "$RESOURCE has no numeric column" }
        return scales
    }
}
