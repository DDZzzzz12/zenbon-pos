package org.example.project.features.customexport.data.query

import org.example.project.features.customexport.domain.catalogue.AggregateFunction
import org.example.project.features.customexport.domain.catalogue.ExportFieldType

/**
 * Runs one Kotlin-reduced aggregate column's [DetailQuery] in chunks of [CHUNK_SIZE] anchors and
 * reduces each anchor's values with [KotlinReduction].
 *
 * Chunked because an `IN` list has a bound-parameter ceiling on every engine; the values are keyed by
 * anchor, so a chunk border cannot move a value to another row.
 *
 * @param fetchDetail runs a rendered detail query, returning `(anchor, value)` pairs in query order —
 *   `ExportQueryRepository.fetchDetail` in production, a fake in a test.
 */
class ExportDetailReducer(
    private val renderer: ExportSqlRenderer,
    private val fetchDetail: (RenderedSql) -> List<Pair<Any, String?>>,
) {
    /**
     * The reduced value per anchor (keyed by the anchor's text), for every anchor of [detail] that has
     * at least one related row. An anchor with none is absent: its cell is blank.
     */
    fun reduce(
        detail: DetailQuery,
        function: AggregateFunction,
        type: ExportFieldType,
    ): Map<String, Any?> {
        val values =
            detail.anchors
                .distinct()
                .chunked(CHUNK_SIZE)
                .flatMap { chunk -> fetchDetail(renderer.render(detail.copy(anchors = chunk))) }
                .groupBy({ (anchor, _) -> anchor.toString() }, { (_, value) -> value })
        return values.mapValues { (_, related) -> KotlinReduction.reduce(function, type, related) }
    }

    companion object {
        /** Anchors per detail query. */
        const val CHUNK_SIZE = 500
    }
}
