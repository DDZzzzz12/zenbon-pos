package org.example.project.testutils.seed.accounting

/**
 * Writes the columns [block] sets on this snapshot in one `UPDATE` and returns the re-read snapshot — the TestDb twin
 * of `testutils.changed`, the explicit form of the `entity.apply { … }` edits the deleted entities allowed.
 */
fun <R : DbRow> R.changed(block: R.() -> Unit): R {
    @Suppress("UNCHECKED_CAST")
    val table = checkNotNull(source) { "$this was not read from a table" } as DbRowTable<R>
    return table.change(this, block)
}
