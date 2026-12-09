package org.example.project.database

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import org.example.project.db.testing.SchemaSnapshot
import org.example.project.db.testing.SqliteTestFile
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * The foreign keys of a fresh SQLite installation against the `type=f` constraints of the Postgres snapshot
 * (table, columns, target, target columns, ON DELETE action). A key the snapshot has and the file lacks, or the
 * reverse, fails the test unless it is listed in [KNOWN_MISSING] / [KNOWN_EXTRA].
 */
class SqliteForeignKeyParityTest {
    private data class Fk(
        val table: String,
        val columns: String,
        val target: String,
        val targetColumns: String,
        val onDelete: String,
    ) {
        override fun toString() = "$table($columns) -> $target($targetColumns) ON DELETE $onDelete"
    }

    private fun postgresKeys(): Set<Fk> {
        val pattern = Regex("""FOREIGN KEY \((.+?)\) REFERENCES (\w+)\((.+?)\) ON UPDATE .+? ON DELETE (.+)$""")
        return requireNotNull(javaClass.classLoader.getResource("fresh-install-schema.pg.snapshot.txt")) { "snapshot missing" }
            .readText()
            .lineSequence()
            .filter { it.startsWith("constraint ") && " type=f " in it }
            .map { line ->
                val table = line.removePrefix("constraint ").substringBefore('.')
                val match = requireNotNull(pattern.find(line.substringAfter(" def="))) { "unparsed foreign key line: $line" }
                val (cols, target, targetCols, action) = match.destructured
                Fk(table, cols.replace(" ", ""), target, targetCols.replace(" ", ""), action.trim())
            }.toSet()
    }

    private fun sqliteKeys(driver: JdbcSqliteDriver): Set<Fk> {
        val keys = mutableSetOf<Fk>()
        SchemaSnapshot.ofSqlite(driver).map { it.name }.forEach { table ->
            val rows = mutableMapOf<Long, MutableList<List<String>>>()
            driver.executeQuery(
                null,
                "SELECT id, \"table\", \"from\", \"to\", on_delete FROM pragma_foreign_key_list('$table') ORDER BY id, seq",
                { c ->
                    while (c.next().value) {
                        rows.getOrPut(c.getLong(0)!!) { mutableListOf() } +=
                            listOf(c.getString(1)!!, c.getString(2)!!, c.getString(3) ?: "id", c.getString(4)!!)
                    }
                    QueryResult.Unit
                },
                0,
            )
            rows.values.forEach { parts ->
                val action = parts.first()[3].let { if (it == "NO ACTION") "RESTRICT" else it }
                keys += Fk(table, parts.joinToString(",") { it[1] }, parts.first()[0], parts.joinToString(",") { it[2] }, action)
            }
        }
        return keys
    }

    @Test
    fun `sqlite foreign keys equal the postgres snapshot except the declared differences`() {
        SqliteTestFile().use { file ->
            InstallationSqliteSchema.open(file.path).close()
            val driver = JdbcSqliteDriver("jdbc:sqlite:${file.path}")
            try {
                val postgres = postgresKeys()
                val sqlite = sqliteKeys(driver)
                assertEquals(KNOWN_MISSING.toSortedSet(), (postgres - sqlite).map { it.toString() }.toSortedSet(), "missing on SQLite")
                assertEquals(KNOWN_EXTRA.toSortedSet(), (sqlite - postgres).map { it.toString() }.toSortedSet(), "extra on SQLite")
            } finally {
                driver.close()
            }
        }
    }

    private companion object {
        /**
         * Postgres keys the SQLite installation does not carry. `bill.clears_sales_invoice_id` is a key between two
         * areas (ecr's bill, accounting's sales_invoice) that neither area's SQLite schema declares; ecr documents it
         * as a plain column, and adding it is not part of S8 (reported to the user).
         */
        val KNOWN_MISSING: Set<String> =
            setOf(
                "bill(clears_sales_invoice_id) -> sales_invoice(id) ON DELETE RESTRICT",
            )

        /** SQLite keys the Postgres snapshot does not carry. */
        val KNOWN_EXTRA: Set<String> = emptySet()
    }
}
