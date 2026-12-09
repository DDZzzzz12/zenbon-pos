package org.example.project.testutils.seed.accounting

/**
 * A [DbRowTable] read, in the shape of `testutils.TestRows`: [count] is a `Long` (as the Exposed `SizedIterable` was;
 * a plain `List.count()` is an `Int`, and `assertEquals(1L, 1)` fails at run time), ordered by id.
 */
class DbRows<R>(
    private val rows: List<R>,
) : Iterable<R> {
    override fun iterator(): Iterator<R> = rows.iterator()

    fun count(): Long = rows.size.toLong()

    fun empty(): Boolean = rows.isEmpty()
}
