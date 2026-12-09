package org.example.project.database

import java.sql.Connection
import java.sql.DatabaseMetaData
import javax.sql.DataSource

/**
 * A database schema as sorted text lines, read from JDBC metadata and `pg_get_*def` only, so it says what the database
 * holds, not what any table object declares. One definition for three users: the boot-time [SchemaDriftCheck], the
 * `postgres-baseline.schema.txt` snapshot it compares against, and the host's `SchemaDump` test helper (which delegates
 * here, so a test and the check can never disagree about what a schema line is).
 *
 * The line shapes are an interface: [SchemaDriftCheck] parses them back. Change one and the snapshot guard fails until
 * the snapshot is regenerated.
 */
object SchemaFingerprint {
    /** Flyway's own bookkeeping: not part of the schema a baseline builds (`baselineAtLatest` creates it afterwards). */
    const val FLYWAY_HISTORY: String = "flyway_schema_history"

    /** A column line's ordinal position: PostgreSQL appends a column an upgrade adds, so position is not compared. */
    private val ORDINAL_POSITION = Regex(" pos=\\d+$")

    /**
     * The comparable schema of [dataSource]: constraints, columns (without their ordinal position), indexes, foreign
     * keys and index definitions, sorted, without Flyway's history table.
     */
    fun lines(dataSource: DataSource): List<String> = dataSource.connection.use { lines(it) }

    /** As [lines], on an open connection. */
    fun lines(conn: Connection): List<String> =
        (
            postgresConstraints(conn) +
                columnsAndIndexes(conn).map { if (it.startsWith("column ")) it.replace(ORDINAL_POSITION, "") else it } +
                foreignKeys(conn) +
                indexDefinitions(conn)
        ).filterNot(::isFlywayHistoryLine).sorted()

    /**
     * Every foreign key of every table: `child.column -> parent.column`, the constraint name, the
     * delete and update rules, the deferrability and the column's position in the key.
     */
    fun foreignKeys(conn: Connection): List<String> {
        val meta = conn.metaData
        return tablesOf(conn)
            .flatMap { table ->
                meta.getImportedKeys(conn.catalog, conn.schema, table).use { rs ->
                    buildList {
                        while (rs.next()) {
                            add(
                                "${rs.getString("FKTABLE_NAME").lowercase()}.${rs.getString("FKCOLUMN_NAME").lowercase()}" +
                                    " -> ${rs.getString("PKTABLE_NAME").lowercase()}.${rs.getString("PKCOLUMN_NAME").lowercase()}" +
                                    " name=${rs.getString("FK_NAME")?.lowercase()}" +
                                    " onDelete=${ruleName(rs.getShort("DELETE_RULE").toInt())}" +
                                    " onUpdate=${ruleName(rs.getShort("UPDATE_RULE").toInt())}" +
                                    " deferrability=${rs.getShort("DEFERRABILITY")}" +
                                    " seq=${rs.getShort("KEY_SEQ")}",
                            )
                        }
                    }
                }
            }.sorted()
    }

    /** Every column (type, size, nullability, default, auto-increment) and every index entry of every table. */
    fun columnsAndIndexes(conn: Connection): List<String> {
        val meta = conn.metaData
        val tables = tablesOf(conn)
        val columns =
            tables.flatMap { table ->
                meta.getColumns(conn.catalog, conn.schema, table, "%").use { rs ->
                    buildList {
                        while (rs.next()) {
                            add(
                                "column ${table.lowercase()}.${rs.getString("COLUMN_NAME").lowercase()}" +
                                    " type=${rs.getString("TYPE_NAME")} size=${rs.getInt("COLUMN_SIZE")}" +
                                    " digits=${rs.getInt("DECIMAL_DIGITS")} nullable=${rs.getString("IS_NULLABLE")}" +
                                    " default=${rs.getString("COLUMN_DEF")} autoinc=${rs.getString("IS_AUTOINCREMENT")}" +
                                    " pos=${rs.getInt("ORDINAL_POSITION")}",
                            )
                        }
                    }
                }
            }
        val indexes =
            tables.flatMap { table ->
                meta.getIndexInfo(conn.catalog, conn.schema, table, false, false).use { rs ->
                    buildList {
                        while (rs.next()) {
                            val name = rs.getString("INDEX_NAME") ?: continue
                            add(
                                "index ${table.lowercase()}.${name.lowercase()}" +
                                    " unique=${!rs.getBoolean("NON_UNIQUE")}" +
                                    " pos=${rs.getShort("ORDINAL_POSITION")} column=${rs.getString("COLUMN_NAME")?.lowercase()}" +
                                    " order=${rs.getString("ASC_OR_DESC")} filter=${rs.getString("FILTER_CONDITION")}",
                            )
                        }
                    }
                }
            }
        return (columns + indexes).sorted()
    }

    /** PostgreSQL only: every constraint of the public schema, with its definition as `pg_get_constraintdef` prints it. */
    fun postgresConstraints(conn: Connection): List<String> =
        conn
            .createStatement()
            .use { st ->
                st
                    .executeQuery(
                        """
                        SELECT t.relname, c.conname, c.contype, pg_get_constraintdef(c.oid)
                        FROM pg_constraint c
                        JOIN pg_class t ON t.oid = c.conrelid
                        JOIN pg_namespace n ON n.oid = t.relnamespace
                        WHERE n.nspname = 'public'
                        """.trimIndent(),
                    ).use { rs ->
                        buildList {
                            while (rs.next()) {
                                add("constraint ${rs.getString(1)}.${rs.getString(2)} type=${rs.getString(3)} def=${rs.getString(4)}")
                            }
                        }
                    }
            }.sorted()

    /** PostgreSQL only: `indexdef <name> <pg_get_indexdef>` for every index of the public schema, constraint-backed ones included. */
    fun indexDefinitions(conn: Connection): List<String> =
        conn
            .createStatement()
            .use { st ->
                st
                    .executeQuery(
                        """
                        SELECT i.relname, pg_get_indexdef(ix.indexrelid)
                        FROM pg_index ix
                        JOIN pg_class i ON i.oid = ix.indexrelid
                        JOIN pg_class t ON t.oid = ix.indrelid
                        JOIN pg_namespace n ON n.oid = t.relnamespace
                        WHERE n.nspname = 'public'
                        """.trimIndent(),
                    ).use { rs ->
                        buildList {
                            while (rs.next()) add("indexdef ${rs.getString(1)} ${rs.getString(2).replace("public.", "")}")
                        }
                    }
            }.sorted()

    private fun isFlywayHistoryLine(line: String): Boolean =
        line.startsWith("column $FLYWAY_HISTORY.") ||
            line.startsWith("index $FLYWAY_HISTORY.") ||
            line.startsWith("constraint $FLYWAY_HISTORY.") ||
            line.startsWith("$FLYWAY_HISTORY.") ||
            line.contains(" -> $FLYWAY_HISTORY.") ||
            line.startsWith("indexdef ") &&
            line.contains(" ON $FLYWAY_HISTORY ")

    private fun tablesOf(conn: Connection): List<String> =
        conn.metaData
            .getTables(conn.catalog, conn.schema, "%", arrayOf("TABLE"))
            .use { rs ->
                buildList { while (rs.next()) add(rs.getString("TABLE_NAME")) }
            }.sorted()

    private fun ruleName(rule: Int): String =
        when (rule) {
            DatabaseMetaData.importedKeyCascade -> "CASCADE"
            DatabaseMetaData.importedKeyRestrict -> "RESTRICT"
            DatabaseMetaData.importedKeySetNull -> "SET_NULL"
            DatabaseMetaData.importedKeyNoAction -> "NO_ACTION"
            DatabaseMetaData.importedKeySetDefault -> "SET_DEFAULT"
            else -> "UNKNOWN($rule)"
        }
}
