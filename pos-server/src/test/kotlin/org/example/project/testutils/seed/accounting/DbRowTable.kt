package org.example.project.testutils.seed.accounting

/**
 * The TestDb twin of `testutils.TestRowTable` (step 5 S4i): column writes and snapshot reads of [DbRow]s over one
 * table, through [AmbientRows] (the open transaction if there is one, else one of their own). [insert] writes the
 * columns its block sets plus [defaults] for the ones it leaves unset (the Exposed `clientDefault`s the old table
 * objects declared, value for value); the database fills the rest. Reads are ordered by id.
 */
class DbRowTable<R : DbRow>(
    private val rows: AmbientRows,
    private val table: String,
    private val factory: () -> R,
    private val defaults: () -> List<Pair<String, Any?>> = { emptyList() },
) {
    /** The table family this table belongs to, for a row's derived reads (`DbSupplier.partner`). */
    internal lateinit var owner: AccountingTables

    /** Inserts one row and returns its snapshot; the values sent stay as sent (a scale-2 `BigDecimal` stays scale 2). */
    fun insert(block: R.() -> Unit): R {
        val sent = factory().apply(block).sent()
        val named = sent.map { it.first }.toSet()
        val values = sent + defaults().filter { it.first !in named }
        val id = rows.insert(table, values)
        val stored = rows.select(table, listOf("id" to id)).single()
        return wrap(stored, overrides = values.toMap())
    }

    fun update(
        id: Long,
        block: R.() -> Unit,
    ) {
        val current = findById(id) ?: error("$table row $id not found")
        val changes = current.collect { current.block() }
        if (changes.isNotEmpty()) check(rows.update(table, id, changes) == 1L) { "$table row $id not found" }
    }

    /** Writes the columns [block] sets on [row] and returns the re-read snapshot (`TestRow.changed`). */
    fun change(
        row: R,
        block: R.() -> Unit,
    ): R {
        update(row.id, block)
        return checkNotNull(findById(row.id))
    }

    fun delete(id: Long) {
        rows.delete(table, id)
    }

    fun findById(id: Long): R? = find("id" to id).firstOrNull()

    /** The row with [id]; throws when there is none. */
    operator fun get(id: Long): R = findById(id) ?: throw NoSuchElementException("$table row $id not found")

    /** The rows whose columns equal [where], by id. */
    fun find(vararg where: Pair<String, Any?>): DbRows<R> = DbRows(rows.select(table, where.toList()).map { wrap(it) })

    fun all(): DbRows<R> = DbRows(rows.select(table).map { wrap(it) })

    fun count(): Long = all().count()

    private fun wrap(
        stored: Map<String, Any?>,
        overrides: Map<String, Any?> = emptyMap(),
    ): R =
        factory().also {
            it.source = this
            it.load(stored, overrides)
        }
}
