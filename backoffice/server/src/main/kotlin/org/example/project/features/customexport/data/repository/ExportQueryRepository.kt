package org.example.project.features.customexport.data.repository

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlPreparedStatement
import org.example.project.db.DatabaseEngine
import org.example.project.features.customexport.data.query.RenderedSql
import org.example.project.features.customexport.domain.catalogue.ExportFieldType
import java.math.BigDecimal

/**
 * Runs the custom export's rendered statements on any [DatabaseEngine] — the one class that executes
 * them. The SQL is dynamic, so it goes through the engine's raw-statement path rather than a generated
 * query. Never opens a transaction: the service calls it inside `tx.run`.
 */
class ExportQueryRepository(
    private val engine: DatabaseEngine,
) {
    /**
     * The main query's rows, each cell read by [columnTypes] (index-aligned with the select list):
     * BOOLEAN as a boolean, MONEY/NUMBER as a [BigDecimal] parsed from the text, DATE/TEXT as the text.
     * A `null` type is a hidden anchor column, read as text.
     */
    fun fetch(
        sql: RenderedSql,
        columnTypes: List<ExportFieldType?>,
    ): List<List<Any?>> =
        engine.driver
            .executeQuery(
                identifier = null,
                sql = sql.sql,
                mapper = { cursor ->
                    val rows = mutableListOf<List<Any?>>()
                    while (cursor.next().value) {
                        rows += columnTypes.mapIndexed { index, type -> cell(cursor, index, type) }
                    }
                    QueryResult.Value(rows)
                },
                parameters = sql.parameters.size,
            ) { bindAll(sql.parameters) }
            .value

    /** A detail query's `(anchor, value)` pairs, both read as text, in query order. */
    fun fetchDetail(sql: RenderedSql): List<Pair<Any, String?>> =
        engine.driver
            .executeQuery(
                identifier = null,
                sql = sql.sql,
                mapper = { cursor ->
                    val rows = mutableListOf<Pair<Any, String?>>()
                    while (cursor.next().value) {
                        rows += checkNotNull(cursor.getString(0)) { "A detail row has no anchor" } to cursor.getString(1)
                    }
                    QueryResult.Value(rows)
                },
                parameters = sql.parameters.size,
            ) { bindAll(sql.parameters) }
            .value

    private fun cell(
        cursor: SqlCursor,
        index: Int,
        type: ExportFieldType?,
    ): Any? =
        when (type) {
            ExportFieldType.BOOLEAN -> cursor.getBoolean(index)
            ExportFieldType.MONEY, ExportFieldType.NUMBER -> cursor.getString(index)?.let { BigDecimal(it) }
            ExportFieldType.DATE, ExportFieldType.TEXT, null -> cursor.getString(index)
        }

    private fun SqlPreparedStatement.bindAll(parameters: List<Any?>) {
        parameters.forEachIndexed { index, value ->
            when (value) {
                null -> bindString(index, null)
                is Long -> bindLong(index, value)
                is Int -> bindLong(index, value.toLong())
                is String -> bindString(index, value)
                is Boolean -> bindBoolean(index, value)
                else -> error("An export cannot bind a ${value::class.simpleName}")
            }
        }
    }
}
