package org.example.project.features.customexport

import org.example.project.database.PostgresBaseline
import org.example.project.db.testing.ColumnShape
import org.example.project.db.testing.EmbeddedPostgresServer
import org.example.project.db.testing.SchemaSnapshot
import org.example.project.features.customexport.domain.catalogue.AggregateFunction
import org.example.project.features.customexport.domain.catalogue.ExportCatalogue
import org.example.project.features.customexport.domain.catalogue.ExportFieldType
import org.example.project.features.customexport.domain.catalogue.ExportPredicate
import org.example.project.features.customexport.domain.catalogue.ExportTableRegistry
import org.example.project.features.customexport.domain.catalogue.ForbiddenExportTargets
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The declared catalogue against a live Postgres catalogue of the production schema.
 *
 * The production schema is what a fresh install creates: [PostgresBaseline] on an empty database. Two
 * things are checked (the foreign-key graph itself is `ExportForeignKeysTest`'s, in `pos-server`, on the
 * same baseline):
 *
 * - **every column the catalogue names exists**, on the table it names it on, and its family fits
 *   what the catalogue renders it as: MONEY → decimal, DATE → timestamp/date, BOOLEAN → boolean,
 *   NUMBER → integer/decimal. That covers registered columns, aggregate value and order columns,
 *   period columns, and each subject's date and shop columns and predicates;
 * - **every denylist entry names something that exists**.
 */
class ExportForeignKeysPostgresTest {
    private val dataSource: DataSource by lazy { productionSchema() }

    @Test
    fun `every column the catalogue names exists with a fitting type`() {
        val columns: Map<String, Map<String, ColumnShape>> =
            SchemaSnapshot.ofPostgres(dataSource).associate { table -> table.name to table.columns.associateBy { it.name } }
        val problems = mutableListOf<String>()

        fun check(
            table: String,
            column: String,
            type: ExportFieldType?,
        ) {
            val shape = columns[table]?.get(column)
            if (shape == null) {
                problems += "$table.$column: no such column"
                return
            }
            val allowed = type?.let(::familiesOf) ?: return
            if (shape.family !in allowed) problems += "$table.$column: $type but the column is ${shape.family}"
        }

        ExportTableRegistry.entries.forEach { entry ->
            entry.columns.forEach { check(entry.table, it.name, it.type) }
            entry.periodColumn?.let { check(entry.table, it, ExportFieldType.DATE) }
            entry.aggregates.forEach { aggregate ->
                val valueType = aggregate.type.takeIf { aggregate.function != AggregateFunction.COUNT }
                aggregate.column?.let { check(entry.table, it, valueType) }
                aggregate.orderColumn?.let { check(entry.table, it, null) }
            }
        }
        ExportCatalogue.subjects.forEach { subject ->
            subject.dateColumn?.let { check(subject.root, it, ExportFieldType.DATE) }
            subject.shopColumn?.let { check(subject.root, it, ExportFieldType.NUMBER) }
            val predicates = listOfNotNull(subject.basePredicate) + subject.toggles.map { it.predicate }
            predicates.flatMap(::columnsOf).forEach { (table, column, type) -> check(table, column, type) }
        }
        assertEquals(emptyList(), problems)
    }

    /**
     * Every denylist entry names something that exists.
     *
     * The catalogue and the denylist are both plain names, so the denylist's spelling is the only
     * thing keeping a denied column out of an export: an entry spelled the Kotlin way
     * (`passwordHash`) or against the wrong table (`terminal` for `terminals`) would match nothing and
     * protect nothing while every check stayed green. Checked against the live schema.
     */
    @Test
    fun `every denylist entry names an existing table, column or column prefix`() {
        val columns: Map<String, Set<String>> =
            SchemaSnapshot.ofPostgres(dataSource).associate { table -> table.name to table.columns.map { it.name }.toSet() }
        val problems = mutableListOf<String>()

        ForbiddenExportTargets.TABLES.filter { it !in columns }.forEach { problems += "table $it: no such table" }
        ForbiddenExportTargets.COLUMNS.forEach { qualified ->
            val table = qualified.substringBefore('.')
            val column = qualified.substringAfter('.')
            if (columns[table]?.contains(column) != true) problems += "column $qualified: no such column"
        }
        ForbiddenExportTargets.COLUMN_PREFIXES.forEach { prefix ->
            val table = prefix.substringBefore('.')
            val columnPrefix = prefix.substringAfter('.')
            val tableColumns = columns[table]
            when {
                !prefix.contains('.') -> problems += "prefix $prefix: not table-qualified"
                tableColumns == null -> problems += "prefix $prefix: no such table"
                tableColumns.none { it.startsWith(columnPrefix) } -> problems += "prefix $prefix: matches no column of $table"
            }
        }
        assertEquals(emptyList(), problems)
    }

    private fun familiesOf(type: ExportFieldType): Set<String>? =
        when (type) {
            ExportFieldType.MONEY -> setOf("decimal")
            ExportFieldType.DATE -> setOf("timestamp", "date")
            ExportFieldType.BOOLEAN -> setOf("boolean")
            ExportFieldType.NUMBER -> setOf("integer", "decimal")
            ExportFieldType.TEXT -> null
        }

    /** Every column a predicate reads, with the type its shape implies (null: any). */
    private fun columnsOf(predicate: ExportPredicate): List<Triple<String, String, ExportFieldType?>> =
        when (predicate) {
            is ExportPredicate.Eq -> listOf(Triple(predicate.table, predicate.column, null))
            is ExportPredicate.Neq -> listOf(Triple(predicate.table, predicate.column, null))
            is ExportPredicate.IsNull -> listOf(Triple(predicate.table, predicate.column, null))
            is ExportPredicate.IsTrue -> listOf(Triple(predicate.table, predicate.column, ExportFieldType.BOOLEAN))
            is ExportPredicate.IsFalse -> listOf(Triple(predicate.table, predicate.column, ExportFieldType.BOOLEAN))
            is ExportPredicate.Positive -> listOf(Triple(predicate.table, predicate.column, ExportFieldType.MONEY))
            is ExportPredicate.AtLeast -> listOf(Triple(predicate.table, predicate.column, ExportFieldType.DATE))
            is ExportPredicate.AtMost -> listOf(Triple(predicate.table, predicate.column, ExportFieldType.DATE))
            is ExportPredicate.And -> predicate.parts.flatMap(::columnsOf)
            is ExportPredicate.Or -> predicate.parts.flatMap(::columnsOf)
        }

    private fun productionSchema(): DataSource = EmbeddedPostgresServer.newDatabaseFromTemplate("baseline", PostgresBaseline::apply)
}
