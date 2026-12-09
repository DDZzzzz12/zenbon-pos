package org.example.project.features.customexport.data.query

/**
 * SQL text and the values bound to its `?` placeholders, in order.
 *
 * Every value is in [parameters]; [sql] holds only catalogue identifiers, which are Kotlin constants.
 */
data class RenderedSql(
    val sql: String,
    val parameters: List<Any?>,
)
