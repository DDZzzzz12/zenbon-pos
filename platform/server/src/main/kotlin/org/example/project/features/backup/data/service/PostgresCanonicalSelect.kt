package org.example.project.features.backup.data.service

import org.example.project.utils.quoteSqlIdentifier
import java.sql.Connection

/**
 * The `COPY (SELECT …) TO STDOUT` that writes one table in the archive's canonical spelling (spec §7), so a Postgres
 * archive is byte-identical to the SQLite one of the same data:
 *
 * - `timestamp` → `yyyy-MM-ddTHH:mm:ss.ffffff`; `timestamptz` → the same in UTC with `Z` (independent of the
 *   session time zone); `time` → `HH:mm:ss`;
 * - `boolean` → `true`/`false`; `real`/`double precision` → the plain shortest decimal with no trailing zeros;
 * - every other type as `COPY` writes it (`numeric` at its column scale, `uuid` lower case, `bytea` as `\x` hex);
 * - rows in primary-key order, text keys under `COLLATE "C"` (byte order, which is SQLite's).
 *
 * Every spelling is one Postgres `COPY FROM` accepts, so an archive written this way still restores on a build
 * from before step 3.
 */
object PostgresCanonicalSelect {
    /** The `COPY` statement for [table] on [conn]'s `public` schema. */
    fun copyOut(
        conn: Connection,
        table: String,
    ): String = "COPY (${select(conn, table)}) TO STDOUT WITH (FORMAT csv, HEADER true)"

    fun select(
        conn: Connection,
        table: String,
    ): String {
        val columns = columnsOf(conn, table)
        require(columns.isNotEmpty()) { "table $table has no columns in public" }
        val select = columns.joinToString(", ") { (name, type) -> "${expression(quoteSqlIdentifier(name), type)} AS ${quoteSqlIdentifier(name)}" }
        val textual = columns.filter { it.second in TEXT_TYPES }.map { it.first }.toSet()
        val order =
            primaryKeyOf(conn, table).ifEmpty { columns.map { it.first } }.joinToString(", ") { key ->
                if (key in textual) "${quoteSqlIdentifier(key)} COLLATE \"C\"" else quoteSqlIdentifier(key)
            }
        return "SELECT $select FROM ${quoteSqlIdentifier(table)} ORDER BY $order"
    }

    private fun expression(
        column: String,
        udt: String,
    ): String =
        when (udt) {
            "timestamp" -> "to_char($column, 'YYYY-MM-DD\"T\"HH24:MI:SS.US')"
            "timestamptz" -> "to_char($column AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS.US\"Z\"')"
            "time" -> "to_char($column, 'HH24:MI:SS')"
            "bool" -> "CASE WHEN $column THEN 'true' WHEN NOT $column THEN 'false' END"
            "float4", "float8" -> "rtrim(rtrim(to_char($column::numeric, 'FM999999999999999990.999999999999999'), '0'), '.')"
            else -> column
        }

    private fun columnsOf(
        conn: Connection,
        table: String,
    ): List<Pair<String, String>> =
        conn
            .prepareStatement(
                "SELECT column_name, udt_name FROM information_schema.columns WHERE table_schema = 'public' AND table_name = ? ORDER BY ordinal_position",
            ).use { ps ->
                ps.setString(1, table)
                ps.executeQuery().use { rs -> generateSequence { if (rs.next()) rs.getString(1) to rs.getString(2) else null }.toList() }
            }

    private fun primaryKeyOf(
        conn: Connection,
        table: String,
    ): List<String> =
        conn
            .prepareStatement(
                """
                SELECT a.attname
                FROM pg_index i
                JOIN pg_class t ON t.oid = i.indrelid
                JOIN pg_namespace n ON n.oid = t.relnamespace AND n.nspname = 'public'
                JOIN LATERAL unnest(i.indkey) WITH ORDINALITY AS k(attnum, ord) ON true
                JOIN pg_attribute a ON a.attrelid = t.oid AND a.attnum = k.attnum
                WHERE i.indisprimary AND t.relname = ?
                ORDER BY k.ord
                """.trimIndent(),
            ).use { ps ->
                ps.setString(1, table)
                ps.executeQuery().use { rs -> generateSequence { if (rs.next()) rs.getString(1) else null }.toList() }
            }

    private val TEXT_TYPES = setOf("varchar", "text", "bpchar")
}
