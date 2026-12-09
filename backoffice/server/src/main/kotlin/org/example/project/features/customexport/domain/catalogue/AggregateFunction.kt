package org.example.project.features.customexport.domain.catalogue

/**
 * How several related rows are reduced to one cell.
 *
 * None of these is ever a join — that is what keeps a to-many relation from multiplying the export's
 * rows. `COUNT` and date `MIN`/`MAX` are correlated scalar subqueries; `LIST` and money/number
 * reductions are reduced in Kotlin from a detail query (`KotlinReduction`).
 */
enum class AggregateFunction {
    COUNT,
    SUM,
    LIST,
    MIN,
    MAX,
}
