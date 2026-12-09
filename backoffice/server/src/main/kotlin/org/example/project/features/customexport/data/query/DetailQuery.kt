package org.example.project.features.customexport.data.query

import org.example.project.features.customexport.domain.catalogue.ExportPredicate
import org.example.project.features.customexport.domain.catalogue.RelationHop

/**
 * The related values behind one Kotlin-reduced aggregate column, for a set of root rows:
 * `SELECT <anchor>, <value> FROM <hops> WHERE <anchor> IN (…) [AND scope] ORDER BY <anchor>, <order>, <value>`.
 *
 * The anchor is the first hop's far column; [anchors] are the values its near column (a root column)
 * holds on the kept main rows. The value comes back as text and [KotlinReduction] reduces it.
 */
data class DetailQuery(
    val hops: List<RelationHop>,
    val valueTable: String,
    val valueColumn: String,
    val orderTable: String?,
    val orderColumn: String?,
    val scope: ExportPredicate?,
    val anchors: List<Any>,
)
