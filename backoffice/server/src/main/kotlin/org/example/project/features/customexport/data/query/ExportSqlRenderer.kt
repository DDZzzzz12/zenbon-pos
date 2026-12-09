package org.example.project.features.customexport.data.query

import org.example.project.db.EngineKind
import org.example.project.features.customexport.domain.catalogue.ExportPredicate
import org.example.project.features.customexport.domain.catalogue.RelationHop

/**
 * Renders an [ExportQuery] or a [DetailQuery] as SQL text plus bound parameters.
 *
 * **Every value is a bound parameter**; only catalogue identifiers — Kotlin constants, never operator
 * input — are spliced into the text, and every column reference is table-qualified. The output is valid
 * on PostgreSQL and on SQLite.
 *
 * One rendering differs by engine: [ExportPredicate.Positive], a decimal sign test, is `CAST(… AS REAL)
 * > 0` on SQLite, where a decimal is TEXT and a text comparison would call `'0.00'` greater than `0`.
 * A float conversion never changes a decimal's sign, so the cast is exact for this test.
 *
 * Not a general query builder: it renders exactly the shapes the runner emits.
 */
class ExportSqlRenderer(
    private val kind: EngineKind,
) {
    /** `SELECT … FROM root [LEFT JOIN …] [WHERE …] ORDER BY … LIMIT ?`. */
    fun render(query: ExportQuery): RenderedSql {
        val out = Output()
        out.sql.append("SELECT ")
        query.select.forEachIndexed { index, item ->
            if (index > 0) out.sql.append(", ")
            selectItem(item, out)
        }
        out.sql.append(" FROM ").append(identifier(query.root))
        query.joins.forEach { hop ->
            out.sql
                .append(" LEFT JOIN ")
                .append(identifier(hop.target))
                .append(" ON ")
                .append(joinCondition(hop))
        }
        query.where?.let {
            out.sql.append(" WHERE ")
            predicate(it, out)
        }
        if (query.orderBy.isNotEmpty()) {
            out.sql.append(" ORDER BY ").append(query.orderBy.joinToString(", ") { orderKey(it.table, it.column, it.nullsLast) })
        }
        out.sql.append(" LIMIT ?")
        out.parameters += query.limit.toLong()
        return out.rendered()
    }

    /** `SELECT anchor, value FROM <hops> WHERE anchor IN (?, …) [AND scope] ORDER BY anchor, [order,] value`. */
    fun render(detail: DetailQuery): RenderedSql {
        require(detail.anchors.isNotEmpty()) { "A detail query needs at least one anchor; an empty IN list is invalid SQL" }
        require((detail.orderTable == null) == (detail.orderColumn == null)) { "An order column needs its table, and only then" }
        val anchor = detail.hops.first()
        val anchorColumn = column(anchor.toTable, anchor.toColumn)
        val value = column(detail.valueTable, detail.valueColumn)
        val out = Output()
        out.sql
            .append("SELECT ")
            .append(anchorColumn)
            .append(", ")
            .append(value)
            .append(" FROM ")
            .append(hopChain(detail.hops))
            .append(" WHERE ")
            .append(anchorColumn)
            .append(" IN (")
            .append(detail.anchors.joinToString(", ") { "?" })
            .append(")")
        out.parameters.addAll(detail.anchors)
        detail.scope?.let {
            out.sql.append(" AND ")
            predicate(it, out)
        }
        out.sql.append(" ORDER BY ").append(anchorColumn)
        if (detail.orderTable != null && detail.orderColumn != null) {
            out.sql.append(", ").append(orderKey(detail.orderTable, detail.orderColumn, nullsLast = true))
        }
        // The value last: ties on the order column are broken deterministically.
        out.sql.append(", ").append(value)
        return out.rendered()
    }

    private fun selectItem(
        item: SelectItem,
        out: Output,
    ) {
        when (item) {
            is SelectItem.Column -> out.sql.append(column(item.table, item.column))
            is SelectItem.Count -> correlatedSubquery("COUNT(*)", item.hops, item.scope, out)
            is SelectItem.DateBound -> correlatedSubquery("${item.function.name}(${column(item.table, item.column)})", item.hops, item.scope, out)
        }
    }

    /**
     * `(SELECT <reduction> FROM <hops> WHERE <first hop's far column> = <its near column> [AND scope])`.
     *
     * The first hop's near column is the outer query's root column: that single reference is what
     * makes the subquery scalar per root row. The remaining hops are INNER-joined — a row that does not
     * exist through the whole chain is not a related row.
     */
    private fun correlatedSubquery(
        reduction: String,
        hops: List<RelationHop>,
        scope: ExportPredicate?,
        out: Output,
    ) {
        require(hops.isNotEmpty()) { "An aggregate needs a relation to correlate its rows through" }
        val anchor = hops.first()
        out.sql
            .append("(SELECT ")
            .append(reduction)
            .append(" FROM ")
            .append(hopChain(hops))
            .append(" WHERE ")
            .append(column(anchor.toTable, anchor.toColumn))
            .append(" = ")
            .append(column(anchor.fromTable, anchor.fromColumn))
        scope?.let {
            out.sql.append(" AND ")
            predicate(it, out)
        }
        out.sql.append(")")
    }

    /** The first hop's target, with every further hop INNER-joined on. */
    private fun hopChain(hops: List<RelationHop>): String =
        buildString {
            append(identifier(hops.first().target))
            hops.drop(1).forEach { hop ->
                append(" INNER JOIN ").append(identifier(hop.target)).append(" ON ").append(joinCondition(hop))
            }
        }

    private fun joinCondition(hop: RelationHop): String = "${column(hop.fromTable, hop.fromColumn)} = ${column(hop.toTable, hop.toColumn)}"

    private fun orderKey(
        table: String,
        column: String,
        nullsLast: Boolean,
    ): String {
        val reference = column(table, column)
        return if (nullsLast) "($reference IS NULL), $reference" else reference
    }

    private fun predicate(
        predicate: ExportPredicate,
        out: Output,
    ) {
        when (predicate) {
            is ExportPredicate.Eq -> bound(predicate.table, predicate.column, "=", predicate.value, out)
            is ExportPredicate.Neq -> bound(predicate.table, predicate.column, "<>", predicate.value, out)
            is ExportPredicate.AtLeast -> bound(predicate.table, predicate.column, ">=", predicate.value, out)
            is ExportPredicate.AtMost -> bound(predicate.table, predicate.column, "<=", predicate.value, out)
            is ExportPredicate.IsNull -> out.sql.append(column(predicate.table, predicate.column)).append(" IS NULL")
            is ExportPredicate.IsTrue -> out.sql.append(column(predicate.table, predicate.column)).append(" = TRUE")
            is ExportPredicate.IsFalse -> out.sql.append(column(predicate.table, predicate.column)).append(" = FALSE")
            is ExportPredicate.Positive -> out.sql.append(positive(column(predicate.table, predicate.column)))
            is ExportPredicate.And -> junction(predicate.parts, " AND ", out)
            is ExportPredicate.Or -> junction(predicate.parts, " OR ", out)
        }
    }

    private fun positive(reference: String): String =
        when (kind) {
            EngineKind.POSTGRES -> "$reference > 0"
            EngineKind.SQLITE -> "CAST($reference AS REAL) > 0"
        }

    private fun bound(
        table: String,
        column: String,
        operator: String,
        value: Any,
        out: Output,
    ) {
        out.sql
            .append(column(table, column))
            .append(' ')
            .append(operator)
            .append(" ?")
        out.parameters += value
    }

    private fun junction(
        parts: List<ExportPredicate>,
        separator: String,
        out: Output,
    ) {
        require(parts.isNotEmpty()) { "An empty AND/OR states nothing" }
        out.sql.append('(')
        parts.forEachIndexed { index, part ->
            if (index > 0) out.sql.append(separator)
            predicate(part, out)
        }
        out.sql.append(')')
    }

    private fun column(
        table: String,
        column: String,
    ): String = "${identifier(table)}.${identifier(column)}"

    /** SQL text and parameters, appended in step so the placeholders and values stay in one order. */
    private class Output {
        val sql = StringBuilder()
        val parameters = mutableListOf<Any?>()

        fun rendered() = RenderedSql(sql.toString(), parameters.toList())
    }

    companion object {
        /**
         * The names that stay quoted in the SQL text — SQL keywords. Quoted they keep their lower case and
         * match on Postgres and SQLite; every other name stays unquoted. `ExportIdentifierQuotingTest` checks
         * every registered name against the fresh-install schema; a newly registered keyword is added here.
         */
        private val QUOTED = setOf("name", "role")

        private val SAFE_IDENTIFIER = Regex("^[a-z_][a-z0-9_]*$")

        /**
         * [name] as it appears in the SQL text: quoted when it is in [QUOTED], bare otherwise.
         *
         * Every identifier is a catalogue constant, never operator input; the check is defence in
         * depth, so a future catalogue entry carrying a quote or a space fails instead of becoming SQL.
         */
        fun identifier(name: String): String {
            require(SAFE_IDENTIFIER.matches(name)) { "Not a plain SQL identifier: '$name'" }
            return if (name in QUOTED) "\"$name\"" else name
        }
    }
}
