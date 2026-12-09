package org.example.project.features.customexport.data.query

import org.example.project.features.customexport.domain.catalogue.ExportPredicate
import org.example.project.features.customexport.domain.catalogue.RelationHop

/**
 * One export run's main query, as data: the root, the to-one hops LEFT-joined onto it (each target
 * once), the selected cells, the row filter, the order and the row cap.
 *
 * Export-local and deliberately small: it holds exactly the shapes the runner emits, and
 * [ExportSqlRenderer] renders it. Not a general query builder.
 */
data class ExportQuery(
    val root: String,
    val joins: List<RelationHop>,
    val select: List<SelectItem>,
    val where: ExportPredicate?,
    val orderBy: List<OrderItem>,
    val limit: Int,
)
