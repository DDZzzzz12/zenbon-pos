package org.example.project.features.customexport.data.query

import org.example.project.features.customexport.domain.catalogue.AggregateFunction
import org.example.project.features.customexport.domain.catalogue.ExportPredicate
import org.example.project.features.customexport.domain.catalogue.RelationHop

/**
 * One cell of an export's select list.
 *
 * The two subquery shapes are the aggregates SQL reduces portably; `LIST` and money/number reductions
 * are not among them — they run in Kotlin over a [DetailQuery] (see [KotlinReduction]).
 */
sealed interface SelectItem {
    /** `table.column`, of the root or of a joined to-one table. */
    data class Column(
        val table: String,
        val column: String,
    ) : SelectItem

    /**
     * `(SELECT COUNT(*) FROM <hops> WHERE <first hop's far column> = <its near column> [AND scope])` —
     * correlated to the outer row through the first hop, the remaining hops INNER-joined.
     */
    data class Count(
        val hops: List<RelationHop>,
        val scope: ExportPredicate?,
    ) : SelectItem

    /** As [Count], reducing `table.column` with [function] — `MIN` or `MAX` over a date. */
    data class DateBound(
        val function: AggregateFunction,
        val hops: List<RelationHop>,
        val table: String,
        val column: String,
        val scope: ExportPredicate?,
    ) : SelectItem {
        init {
            require(function == AggregateFunction.MIN || function == AggregateFunction.MAX) {
                "A date bound is a MIN or a MAX, not $function"
            }
        }
    }
}
