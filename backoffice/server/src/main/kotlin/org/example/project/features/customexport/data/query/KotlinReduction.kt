package org.example.project.features.customexport.data.query

import org.example.project.features.customexport.domain.catalogue.AggregateFunction
import org.example.project.features.customexport.domain.catalogue.ExportAggregate
import org.example.project.features.customexport.domain.catalogue.ExportFieldType
import java.math.BigDecimal

/**
 * The aggregates reduced in Kotlin rather than in SQL, on every engine — one code path.
 *
 * `LIST` because no portable SQL keeps its order: `string_agg(… ORDER BY …)` is Postgres-only and
 * SQLite's `group_concat` order is unspecified before 3.44. `SUM`/`MIN`/`MAX` over money or numbers
 * because money is never summed in SQL: SQLite holds decimals as TEXT and would sum them as floats.
 * `COUNT` and `MIN`/`MAX` over dates stay in SQL — they are portable.
 *
 * As in SQL, a reduction over no value is `null` — a blank cell, distinct from a total of zero.
 *
 * A `LIST` keeps the order its detail query returned, which is the engine's `ORDER BY` and so its
 * collation: Postgres sorts text by locale, SQLite by bytes. Mixed-case text values can therefore
 * list in a different order per engine. The only `LIST` today (IBANs) is unaffected; a new text
 * `LIST` that must match across engines should be sorted here instead.
 */
object KotlinReduction {
    /** What separates two values of a `LIST` cell. */
    const val LIST_SEPARATOR = ", "

    /** Whether [aggregate] is reduced here, from a [DetailQuery], instead of by a correlated subquery. */
    fun isKotlinReduced(aggregate: ExportAggregate): Boolean =
        when (aggregate.function) {
            AggregateFunction.LIST -> true
            AggregateFunction.SUM, AggregateFunction.MIN, AggregateFunction.MAX ->
                aggregate.type == ExportFieldType.MONEY || aggregate.type == ExportFieldType.NUMBER
            AggregateFunction.COUNT -> false
        }

    /**
     * [values], in their query order, reduced by [function]. Nulls are dropped first; nothing left
     * gives `null`. `LIST` yields the text joined with [LIST_SEPARATOR]; the others a [BigDecimal],
     * compared numerically (`9.00` < `10.00`) and summed exactly.
     */
    fun reduce(
        function: AggregateFunction,
        type: ExportFieldType,
        values: List<String?>,
    ): Any? {
        val present = values.filterNotNull()
        if (present.isEmpty()) return null
        if (function == AggregateFunction.LIST) return present.joinToString(LIST_SEPARATOR)
        require(type == ExportFieldType.MONEY || type == ExportFieldType.NUMBER) {
            "$function is reduced in Kotlin only over money or numbers, not $type"
        }
        val numbers = present.map { BigDecimal(it) }
        return when (function) {
            AggregateFunction.SUM -> numbers.reduce(BigDecimal::add)
            AggregateFunction.MIN -> numbers.min()
            AggregateFunction.MAX -> numbers.max()
            AggregateFunction.COUNT, AggregateFunction.LIST -> error("$function is not reduced in Kotlin")
        }
    }
}
