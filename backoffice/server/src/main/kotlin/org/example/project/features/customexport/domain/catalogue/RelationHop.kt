package org.example.project.features.customexport.domain.catalogue

/**
 * One join in a path: from a column already in the query to a column of [target].
 *
 * Always applied as a LEFT join — a partner with no creditor role is still a partner, and an inner
 * join would silently drop exactly the rows an operator is most likely hunting for.
 *
 * Named by SQL names: the join condition is `fromTable.fromColumn = toTable.toColumn`, and
 * [toTable] is always [target]. Whether the hop follows its foreign key forwards or backwards is
 * [ExportForeignKeys.isForward].
 */
data class RelationHop(
    val target: String,
    val fromTable: String,
    val fromColumn: String,
    val toTable: String,
    val toColumn: String,
)
