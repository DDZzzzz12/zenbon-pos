package org.example.project.features.customexport.domain.catalogue

/**
 * A row filter of the catalogue — a toggle's or a subject's base predicate — as data, naming tables
 * and columns by their SQL names.
 *
 * A closed set of shapes, exactly the ones the catalogue's filters use, so the runner can render each
 * one on every engine. Every value ([Eq.value], [Neq.value]) becomes a bound parameter; an enum is
 * stated as its stored name, never as the Kotlin enum.
 *
 * One sealed hierarchy, one file: the shapes are one type and are only ever read together.
 */
sealed interface ExportPredicate {
    /** `table.column = value`. */
    data class Eq(
        val table: String,
        val column: String,
        val value: Any,
    ) : ExportPredicate

    /** `table.column <> value`. A NULL column satisfies neither [Eq] nor this, as in SQL. */
    data class Neq(
        val table: String,
        val column: String,
        val value: Any,
    ) : ExportPredicate

    /** `table.column IS NULL`. */
    data class IsNull(
        val table: String,
        val column: String,
    ) : ExportPredicate

    /** `table.column = TRUE`, for a boolean column. */
    data class IsTrue(
        val table: String,
        val column: String,
    ) : ExportPredicate

    /** `table.column = FALSE`, for a boolean column. */
    data class IsFalse(
        val table: String,
        val column: String,
    ) : ExportPredicate

    /**
     * `table.column > 0`, for a decimal column.
     *
     * Its own shape rather than a general comparison because it is the one place engines differ: a
     * decimal is TEXT on SQLite, where a text comparison would call `'0.00'` greater than `0`, so the
     * renderer converts it there first. A float conversion never changes a decimal's sign.
     */
    data class Positive(
        val table: String,
        val column: String,
    ) : ExportPredicate

    /**
     * `table.column >= value` — an inclusive lower bound, the runner's date range and period scope.
     * Never declared by the catalogue: the value is an operator's bound, so the runner builds it.
     */
    data class AtLeast(
        val table: String,
        val column: String,
        val value: Any,
    ) : ExportPredicate

    /** `table.column <= value` — the inclusive upper bound matching [AtLeast]. */
    data class AtMost(
        val table: String,
        val column: String,
        val value: Any,
    ) : ExportPredicate

    /** Every part holds. */
    data class And(
        val parts: List<ExportPredicate>,
    ) : ExportPredicate

    /** At least one part holds. */
    data class Or(
        val parts: List<ExportPredicate>,
    ) : ExportPredicate
}
