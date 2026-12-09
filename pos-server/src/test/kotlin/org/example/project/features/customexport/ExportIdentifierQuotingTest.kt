package org.example.project.features.customexport

import org.example.project.features.customexport.data.query.ExportSqlRenderer
import org.example.project.features.customexport.domain.catalogue.ExportCatalogue
import org.example.project.features.customexport.domain.catalogue.ExportForeignKeys
import org.example.project.features.customexport.domain.catalogue.ExportPredicate
import org.example.project.features.customexport.domain.catalogue.ExportResidualPredicates
import org.example.project.features.customexport.domain.catalogue.ExportTableRegistry
import org.example.project.testutils.seed.TestDbScope
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Decision 8: every identifier the renderer writes names a table or column that exists. The renderer quotes a fixed
 * set of names (reserved words) and leaves the rest bare; Postgres folds a bare name to lower case and keeps a quoted
 * one as written, so a renderer that quotes one name more or fewer — or a catalogue name that differs from the
 * schema's — names a column that does not exist.
 *
 * Every registered table, every column a field, aggregate, predicate or foreign key names, and every subject's root id
 * column are checked against the fresh-install schema on TestDb (step 5 S4f; on H2 this compared the renderer's
 * quoting with Exposed's, which goes with the Exposed table objects).
 */
@Tag("testdb")
@DisplayName("Export identifier quoting matches the schema")
class ExportIdentifierQuotingTest {
    private fun referencedColumns(): Set<Pair<String, String>> =
        buildSet {
            ExportTableRegistry.entries.forEach { entry ->
                entry.columns.forEach { add(entry.table to it.name) }
                entry.aggregates.forEach { aggregate ->
                    aggregate.column?.let { add(entry.table to it) }
                    aggregate.orderColumn?.let { add(entry.table to it) }
                }
                entry.periodColumn?.let { add(entry.table to it) }
                add(entry.table to entry.idColumn)
            }
            ExportForeignKeys.all.forEach {
                add(it.table to it.column)
                add(it.refTable to it.refColumn)
            }
            ExportCatalogue.subjects.forEach { subject ->
                subject.shopColumn?.let { add(subject.root to it) }
                subject.dateColumn?.let { add(subject.root to it) }
                subject.basePredicate?.let { addAll(columnsOf(it)) }
                subject.toggles.forEach { addAll(columnsOf(it.predicate)) }
            }
            listOf(
                ExportResidualPredicates.salesInvoiceStillOpen,
                ExportResidualPredicates.salesInvoiceIssued,
                ExportResidualPredicates.invoiceStillOpen,
                ExportResidualPredicates.invoiceUnpaid,
            ).forEach { addAll(columnsOf(it)) }
        }

    /** Every (table, column) a predicate tree reads, through every nesting level. */
    private fun columnsOf(predicate: ExportPredicate): List<Pair<String, String>> =
        when (predicate) {
            is ExportPredicate.Eq -> listOf(predicate.table to predicate.column)
            is ExportPredicate.Neq -> listOf(predicate.table to predicate.column)
            is ExportPredicate.IsNull -> listOf(predicate.table to predicate.column)
            is ExportPredicate.IsTrue -> listOf(predicate.table to predicate.column)
            is ExportPredicate.IsFalse -> listOf(predicate.table to predicate.column)
            is ExportPredicate.Positive -> listOf(predicate.table to predicate.column)
            is ExportPredicate.AtLeast -> listOf(predicate.table to predicate.column)
            is ExportPredicate.AtMost -> listOf(predicate.table to predicate.column)
            is ExportPredicate.And -> predicate.parts.flatMap(::columnsOf)
            is ExportPredicate.Or -> predicate.parts.flatMap(::columnsOf)
        }

    @Test
    fun `every registered table and column is named as the schema names it`() {
        TestDbScope.open(bootDefaults = false).use { db ->
            val columns = referencedColumns()
            assertTrue(columns.size > 100, "the walk found only ${columns.size} columns")
            val mismatches =
                ExportTableRegistry.entries.mapNotNull { entry ->
                    unresolved(db, "SELECT 1 FROM ${ExportSqlRenderer.identifier(entry.table)} WHERE FALSE", "table ${entry.table}")
                } +
                    columns.mapNotNull { (tableName, columnName) ->
                        unresolved(
                            db,
                            "SELECT ${ExportSqlRenderer.identifier(columnName)} FROM ${ExportSqlRenderer.identifier(tableName)} WHERE FALSE",
                            "column $tableName.$columnName",
                        )
                    }
            assertEquals(emptyList(), mismatches)
        }
    }

    @Test
    fun `every subject's declared root id is the table's primary key column`() {
        TestDbScope.open(bootDefaults = false).use { db ->
            ExportCatalogue.subjects.forEach { subject ->
                val primaryKey =
                    db.sql.strings(
                        """
                        SELECT a.attname FROM pg_index i
                        JOIN pg_class t ON t.oid = i.indrelid
                        JOIN pg_namespace n ON n.oid = t.relnamespace
                        JOIN pg_attribute a ON a.attrelid = t.oid AND a.attnum = ANY(i.indkey)
                        WHERE i.indisprimary AND n.nspname = 'public' AND t.relname = ?
                        """.trimIndent(),
                        subject.root,
                    )
                assertEquals(primaryKey.singleOrNull(), ExportTableRegistry.entryFor(subject.root)?.idColumn, "root id of ${subject.key}")
            }
        }
    }

    /** A sentence when [sql] does not compile against the schema, else null. */
    private fun unresolved(
        db: TestDbScope,
        sql: String,
        what: String,
    ): String? = runCatching { db.sql.query(sql, emptyArray()) { } }.exceptionOrNull()?.let { "$what: ${it.message?.lineSequence()?.first()}" }
}
