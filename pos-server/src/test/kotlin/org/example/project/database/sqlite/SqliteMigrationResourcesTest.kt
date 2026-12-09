package org.example.project.database.sqlite

import org.example.project.database.SqliteMigrationResources
import org.junit.jupiter.api.Test
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SqliteMigrationResourcesTest {
    private fun loaderWith(vararg files: Pair<String, String>): URLClassLoader {
        val root = Files.createTempDirectory("sqlite-steps").toFile()
        val dir = File(root, "db/sqlite-migration").apply { mkdirs() }
        files.forEach { (name, text) -> File(dir, name).writeText(text) }
        return URLClassLoader(arrayOf(root.toURI().toURL()), null)
    }

    @Test
    fun `split ignores a semicolon inside a string literal`() {
        val statements = SqliteMigrationResources.split("UPDATE t SET a = 'x;y' WHERE id = 1;\nDELETE FROM t;")
        assertEquals(listOf("UPDATE t SET a = 'x;y' WHERE id = 1", "DELETE FROM t"), statements)
    }

    @Test
    fun `split drops comment-only input to an empty list`() {
        assertEquals(emptyList(), SqliteMigrationResources.split("-- SQLite needs no change for this version.\n-- it's fine;\n"))
    }

    @Test
    fun `a trigger with a begin end body is one statement`() {
        val sql =
            "CREATE TRIGGER trg AFTER INSERT ON t BEGIN\n  UPDATE t SET a = 1;\n  UPDATE t SET b = CASE WHEN a > 0 THEN 1 ELSE 2 END;\nEND;\nDELETE FROM t;"
        val statements = SqliteMigrationResources.split(sql)
        assertEquals(2, statements.size)
        assertTrue(statements[0].startsWith("CREATE TRIGGER trg") && statements[0].endsWith("END"), statements[0])
        assertEquals("DELETE FROM t", statements[1])
    }

    @Test
    fun `a literal holding double dash and semicolon survives, also across lines`() {
        val statements = SqliteMigrationResources.split("INSERT INTO t VALUES ('a -- b; c\n-- not a comment\nd''s');\nSELECT 1;")
        assertEquals(listOf("INSERT INTO t VALUES ('a -- b; c\n-- not a comment\nd''s')", "SELECT 1"), statements)
    }

    @Test
    fun `block comments and quoted identifiers are handled`() {
        val statements = SqliteMigrationResources.split("/* a ; b */ SELECT 1 /* ; */ FROM \"we;ird--name\";\nSELECT [x;y] FROM t -- tail; here\n;")
        val normalized = statements.map { it.replace(Regex("\\s+"), " ") }
        assertEquals(listOf("SELECT 1 FROM \"we;ird--name\"", "SELECT [x;y] FROM t"), normalized)
    }

    @Test
    fun `a file named V143__x sql loads as version 143 with description x`() {
        val steps = SqliteMigrationResources.load(loaderWith("V143__x.sql" to "ALTER TABLE t ADD COLUMN c TEXT;", ".gitkeep" to ""))
        assertEquals(listOf(143), steps.map { it.version })
        assertEquals("x", steps.single().description)
        assertEquals(listOf("ALTER TABLE t ADD COLUMN c TEXT"), steps.single().statements)
    }

    @Test
    fun `a file that does not match V n __ text sql fails the load`() {
        assertFailsWith<IllegalStateException> { SqliteMigrationResources.load(loaderWith("notes.sql" to "")) }
    }
}
