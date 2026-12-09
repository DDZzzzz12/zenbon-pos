package org.example.project.features.backup.data.service

import org.example.project.db.archive.ArchiveCatalog
import org.example.project.db.archive.ArchiveColumn
import org.example.project.db.archive.ArchiveTable
import org.example.project.db.archive.ColumnFamily
import java.sql.Connection

/**
 * Reads the archive shape (family, scale, primary key) of the tables in a Postgres `public` schema. The Postgres
 * engine tallies its archives with it, and `ArchiveCatalogSnapshotPostgresTest` checks `db/archive-columns.tsv`
 * against it, so the catalog SQLite uses and what Postgres writes cannot disagree.
 */
object PostgresArchiveShape {
    /** Every user table but `flyway_schema_history`. */
    fun catalog(conn: Connection): ArchiveCatalog {
        val columns = linkedMapOf<String, MutableList<ArchiveColumn>>()
        conn
            .prepareStatement(
                """
                SELECT c.table_name, c.column_name, c.udt_name, c.numeric_scale
                FROM information_schema.columns c
                JOIN pg_tables t ON t.tablename = c.table_name AND t.schemaname = 'public'
                WHERE c.table_schema = 'public' AND c.table_name <> 'flyway_schema_history'
                ORDER BY c.table_name, c.ordinal_position
                """.trimIndent(),
            ).use { ps ->
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        val table = rs.getString("table_name")
                        val name = rs.getString("column_name")
                        val family = family(rs.getString("udt_name"), "$table.$name")
                        val scale =
                            if (family == ColumnFamily.DECIMAL) {
                                (rs.getObject("numeric_scale") as? Number)?.toInt() ?: error("$table.$name is numeric without a scale")
                            } else {
                                null
                            }
                        columns.getOrPut(table) { mutableListOf() } += ArchiveColumn(name, family, scale)
                    }
                }
            }
        val keys = primaryKeys(conn)
        return ArchiveCatalog(columns.mapValues { (table, cols) -> ArchiveTable(table, cols, keys[table].orEmpty()) })
    }

    private fun primaryKeys(conn: Connection): Map<String, List<String>> {
        val keys = linkedMapOf<String, List<String>>()
        conn
            .prepareStatement(
                """
                SELECT t.relname, a.attname
                FROM pg_index i
                JOIN pg_class t ON t.oid = i.indrelid
                JOIN pg_namespace n ON n.oid = t.relnamespace AND n.nspname = 'public'
                JOIN LATERAL unnest(i.indkey) WITH ORDINALITY AS k(attnum, ord) ON true
                JOIN pg_attribute a ON a.attrelid = t.oid AND a.attnum = k.attnum
                WHERE i.indisprimary
                ORDER BY t.relname, k.ord
                """.trimIndent(),
            ).use { ps ->
                ps.executeQuery().use { rs ->
                    while (rs.next()) keys[rs.getString(1)] = keys[rs.getString(1)].orEmpty() + rs.getString(2)
                }
            }
        return keys
    }

    private fun family(
        udt: String,
        column: String,
    ): ColumnFamily =
        when (udt) {
            "numeric" -> ColumnFamily.DECIMAL
            "bool" -> ColumnFamily.BOOLEAN
            "int2", "int4", "int8" -> ColumnFamily.INTEGER
            "float4", "float8" -> ColumnFamily.REAL
            "varchar", "text", "bpchar" -> ColumnFamily.TEXT
            "jsonb", "json" -> ColumnFamily.JSON
            "bytea" -> ColumnFamily.BINARY
            "timestamp" -> ColumnFamily.TIMESTAMP
            "timestamptz" -> ColumnFamily.TIMESTAMPTZ
            "date" -> ColumnFamily.DATE
            "time" -> ColumnFamily.TIME
            "uuid" -> ColumnFamily.UUID
            else -> error("$column: no archive family for Postgres type $udt")
        }
}
