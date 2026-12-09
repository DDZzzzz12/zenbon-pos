package org.example.project.db.archive

import org.example.project.money.Decimal

/**
 * Counts the rows of one table's CSV and sums its DECIMAL columns, exactly, in [Decimal]. The same code tallies
 * what an engine writes and what a restore reads back, so both engines are judged by one rule. A NULL adds
 * nothing; every DECIMAL column of [table] gets a total (zero when it has no value).
 */
class ManifestTally(
    private val table: ArchiveTable,
) {
    private var rows = 0L
    private val sums: MutableMap<String, Decimal> =
        table.columns.filter { it.family == ColumnFamily.DECIMAL }.associateTo(linkedMapOf()) { it.name to Decimal.ZERO }
    private var indexes: List<Pair<Int, String>>? = null

    fun accept(
        header: List<String?>,
        row: List<String?>,
    ) {
        val idx = indexes ?: header.mapIndexedNotNull { i, name -> if (name != null && name in sums) i to name else null }.also { indexes = it }
        rows++
        idx.forEach { (i, name) ->
            row.getOrNull(i)?.let { sums[name] = sums.getValue(name) + Decimal.parse(it) }
        }
    }

    fun result(): TableManifest =
        TableManifest(
            rows = rows,
            totals = sums.mapValues { (name, sum) -> sum.setScale(requireNotNull(table.column(name)?.scale)).toPlainString() },
        )

    companion object {
        /** Tallies a whole CSV text (header first) of [table]. */
        fun of(
            table: ArchiveTable,
            csv: CharIterator,
        ): TableManifest {
            val tally = ManifestTally(table)
            val reader = CsvReader(csv)
            if (!reader.hasNext()) return tally.result()
            val header = reader.next()
            reader.forEach { tally.accept(header, it) }
            return tally.result()
        }
    }
}
