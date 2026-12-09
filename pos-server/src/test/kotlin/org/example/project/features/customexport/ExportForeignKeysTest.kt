package org.example.project.features.customexport

import org.example.project.features.customexport.domain.catalogue.ExportForeignKey
import org.example.project.features.customexport.domain.catalogue.ExportForeignKeys
import org.example.project.features.customexport.domain.catalogue.ExportTableRegistry
import org.example.project.testutils.seed.TestDbScope
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * The declared foreign-key graph equals the fresh-install schema's.
 *
 * `ExportForeignKeys` replaced a walk over Exposed's metadata. On H2 this test derived the old walk's list from the
 * Exposed table objects and compared it including order; since step 5 S4f it reads the live catalogue of the TestDb
 * schema (the fresh-install baseline, what an install actually runs on): every single-column foreign key between two
 * registered tables, with whether its column is unique on its own (a single-column primary key or unique index). A
 * composite unique index does not qualify. Compared as a set — a catalogue has no order; the order of the catalogue's
 * paths is pinned by `ExportCatalogueSnapshotTest`.
 *
 * `ExportForeignKeysPostgresTest` in `:backoffice-server` checks, on the same baseline, that every column the catalogue
 * and the denylist name exists.
 */
@Tag("testdb")
@DisplayName("Export foreign keys")
class ExportForeignKeysTest {
    private val registered: Set<String> = ExportTableRegistry.entries.map { it.table }.toSet()

    @Test
    fun `the declared foreign keys are exactly the schema's foreign keys among registered tables`() {
        TestDbScope.open(bootDefaults = false).use { db ->
            val live = liveForeignKeys(db).filter { it.table in registered && it.refTable in registered }
            assertEquals(live.map(::line).sorted(), ExportForeignKeys.all.map(::line).sorted())
        }
    }

    @Test
    fun `every registered table is a table of the schema`() {
        TestDbScope.open(bootDefaults = false).use { db ->
            val tables = db.sql.strings("SELECT tablename FROM pg_tables WHERE schemaname = 'public'").toSet()
            assertEquals(emptyList(), ExportTableRegistry.entries.map { it.table }.filter { it !in tables })
        }
    }

    /** Single-column foreign keys of the public schema, with the uniqueness of the key column. */
    private fun liveForeignKeys(db: TestDbScope): List<ExportForeignKey> {
        val unique =
            db.sql
                .rows(
                    """
                    SELECT t.relname AS tab, a.attname AS col
                    FROM pg_index i
                    JOIN pg_class t ON t.oid = i.indrelid
                    JOIN pg_namespace n ON n.oid = t.relnamespace
                    JOIN pg_attribute a ON a.attrelid = t.oid AND a.attnum = i.indkey[0]
                    WHERE n.nspname = 'public' AND i.indisunique AND i.indnatts = 1
                    """.trimIndent(),
                ).map { it["tab"].toString() to it["col"].toString() }
                .toSet()
        return db.sql
            .rows(
                """
                SELECT t.relname AS tab, a.attname AS col, rt.relname AS ref_tab, ra.attname AS ref_col
                FROM pg_constraint c
                JOIN pg_class t ON t.oid = c.conrelid
                JOIN pg_namespace n ON n.oid = t.relnamespace
                JOIN pg_class rt ON rt.oid = c.confrelid
                JOIN pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = c.conkey[1]
                JOIN pg_attribute ra ON ra.attrelid = c.confrelid AND ra.attnum = c.confkey[1]
                WHERE n.nspname = 'public' AND c.contype = 'f' AND array_length(c.conkey, 1) = 1
                """.trimIndent(),
            ).map { row ->
                val table = row["tab"].toString()
                val column = row["col"].toString()
                ExportForeignKey(table, column, row["ref_tab"].toString(), row["ref_col"].toString(), unique = (table to column) in unique)
            }
    }

    private fun line(fk: ExportForeignKey): String = "${fk.table}.${fk.column} -> ${fk.refTable}.${fk.refColumn} unique=${fk.unique}"
}
