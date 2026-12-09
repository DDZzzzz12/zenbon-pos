package org.example.project.database

/**
 * The outcome of [SchemaDriftCheck]: how a live schema differs from the baseline snapshot. Report only; nothing in the
 * server acts on it. [failure] is set when the check itself could not run (then [differences] is empty and the count is
 * unknown, not zero).
 */
data class DriftReport(
    val differences: List<SchemaDifference>,
    val failure: String? = null,
) {
    /** The number of differences. */
    val count: Int get() = differences.size

    /** True when the check ran and found nothing. */
    val isClean: Boolean get() = failure == null && differences.isEmpty()

    /** The differences grouped by kind, in declaration order of [DriftKind]. */
    fun byKind(): Map<DriftKind, List<SchemaDifference>> = differences.groupBy { it.kind }.toSortedMap()

    /** The `/health` line: `Schema drift: N`, or `Schema drift: unknown` when the check could not run. */
    fun healthLine(): String = if (failure != null) "Schema drift: unknown" else "Schema drift: $count"
}
