package org.example.project.db.testing

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import javax.sql.DataSource

object SchemaSnapshot {
    /** SQLite carries no logical types at runtime; families here come from the declared type only (see SchemaParity). */
    fun ofSqlite(driver: SqlDriver): List<TableShape> {
        val tables =
            query(driver, "SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' ORDER BY name") {
                it.getString(0)!!
            }
        return tables.map { table ->
            val columns =
                query(driver, "PRAGMA table_info('$table')") {
                    val pk = it.getLong(5)!! > 0
                    ColumnShape(
                        name = it.getString(1)!!,
                        family = sqliteFamily(it.getString(2)),
                        nullable = it.getLong(3) == 0L && !pk,
                        default = normalizeDefault(it.getString(4)),
                        declaredType = it.getString(2),
                    )
                }
            val uniques =
                query(driver, "PRAGMA index_list('$table')") { Triple(it.getString(1)!!, it.getLong(2)!! == 1L, it.getString(3)) }
                    .filter { (_, unique, origin) -> unique && origin != "pk" }
                    .map { (index, _, _) -> query(driver, "PRAGMA index_info('$index')") { it.getString(2)!! }.toSet() }
                    .toSet()
            TableShape(table, columns, uniques)
        }
    }

    fun ofPostgres(dataSource: DataSource): List<TableShape> =
        dataSource.connection.use { conn ->
            val columns = linkedMapOf<String, MutableList<ColumnShape>>()
            conn
                .createStatement()
                .executeQuery(
                    """
                    SELECT c.table_name, c.column_name, c.data_type, c.is_nullable, c.column_default
                    FROM information_schema.columns c
                    JOIN information_schema.tables t
                      ON t.table_schema = c.table_schema AND t.table_name = c.table_name AND t.table_type = 'BASE TABLE'
                    WHERE c.table_schema = 'public'
                    ORDER BY c.table_name, c.ordinal_position
                    """.trimIndent(),
                ).use { rs ->
                    while (rs.next()) {
                        val default = rs.getString(5)
                        columns.getOrPut(rs.getString(1)) { mutableListOf() } +=
                            ColumnShape(
                                name = rs.getString(2),
                                family = postgresFamily(rs.getString(3)),
                                nullable = rs.getString(4) == "YES",
                                default = if (default?.startsWith("nextval(") == true) null else normalizeDefault(default),
                            )
                    }
                }
            val uniques = mutableMapOf<String, MutableMap<Long, MutableSet<String>>>()
            conn
                .createStatement()
                .executeQuery(
                    """
                    SELECT t.relname, i.indexrelid::bigint, a.attname
                    FROM pg_index i
                    JOIN pg_class t ON t.oid = i.indrelid
                    JOIN pg_namespace n ON n.oid = t.relnamespace
                    JOIN pg_attribute a ON a.attrelid = t.oid AND a.attnum = ANY (i.indkey)
                    WHERE n.nspname = 'public' AND i.indisunique AND NOT i.indisprimary
                    """.trimIndent(),
                ).use { rs ->
                    while (rs.next()) {
                        uniques.getOrPut(rs.getString(1)) { mutableMapOf() }.getOrPut(rs.getLong(2)) { mutableSetOf() } += rs.getString(3)
                    }
                }
            columns.map { (table, cols) ->
                TableShape(
                    table,
                    cols,
                    uniques[table]
                        ?.values
                        ?.map { it.toSet() }
                        ?.toSet()
                        .orEmpty(),
                )
            }
        }

    private fun <T> query(
        driver: SqlDriver,
        sql: String,
        map: (SqlCursor) -> T,
    ): List<T> =
        driver
            .executeQuery(
                null,
                sql,
                { cursor ->
                    val rows = mutableListOf<T>()
                    while (cursor.next().value) rows += map(cursor)
                    QueryResult.Value(rows)
                },
                0,
            ).value

    private fun sqliteFamily(declared: String?): String =
        when (declared?.uppercase()) {
            "INTEGER", "INT" -> "integer"
            "REAL" -> "float"
            "BLOB" -> "binary"
            else -> "text"
        }

    private fun postgresFamily(dataType: String): String =
        when (dataType) {
            "smallint", "integer", "bigint" -> "integer"
            "numeric" -> "decimal"
            "real", "double precision" -> "float"
            "boolean" -> "boolean"
            "timestamp without time zone" -> "timestamp"
            "timestamp with time zone" -> "timestamptz"
            "bytea" -> "binary"
            "uuid" -> "uuid"
            "json", "jsonb" -> "json"
            "date" -> "date"
            else -> "text"
        }

    /** `'X'` and `'X'::character varying` both become `X`; other expressions pass through. */
    private fun normalizeDefault(raw: String?): String? {
        val literal = raw?.trim()?.substringBefore("::") ?: return null
        return if (literal.length >= 2 && literal.startsWith("'") && literal.endsWith("'")) {
            literal.substring(1, literal.length - 1).replace("''", "'")
        } else {
            literal
        }
    }
}
