package org.example.project.db.sqlite

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executors
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Pins that the application-defined `lower()` replaces SQLite's ASCII-only built-in on every connection. */
class UnicodeLowerFunctionTest {
    private val directory: File = Files.createTempDirectory("db-lower").toFile()
    private val driver: SqlDriver = SqliteDrivers.openFile(File(directory, "test.db").absolutePath)

    @AfterEach
    fun cleanUp() {
        driver.close()
        directory.deleteRecursively()
    }

    private fun text(sql: String): String? =
        driver
            .executeQuery(
                null,
                sql,
                { cursor ->
                    cursor.next()
                    QueryResult.Value(cursor.getString(0))
                },
                0,
            ).value

    @Test
    fun `lower folds umlauts, which the built-in leaves alone`() {
        assertEquals("überbacken äpfel öl", text("SELECT lower('ÜBERBACKEN ÄPFEL ÖL')"))
        assertEquals("abc", text("SELECT lower('AbC')"))
    }

    @Test
    fun `sharp s stays and the dotted capital I follows Kotlin's Locale ROOT rules`() {
        assertEquals("straße", text("SELECT lower('STRAßE')"))
        assertEquals("i̇", text("SELECT lower('İ')"))
        assertEquals("i̇".lowercase(), "İ".lowercase())
    }

    @Test
    fun `lower keeps NULL and renders non-text values like the built-in`() {
        assertNull(text("SELECT lower(NULL)"))
        assertEquals("12", text("SELECT lower(12)"))
    }

    @Test
    fun `LIKE over a lowered column and a Kotlin-lowered pattern matches`() {
        val pattern = "%${"ÜBER".lowercase()}%"
        assertEquals("1", text("SELECT lower('Überbacken') LIKE '$pattern'"))
        assertEquals("0", text("SELECT lower('Unter') LIKE '$pattern'"))
    }

    @Test
    fun `every connection the driver opens has the function, also on other threads`() {
        // One connection first, as the server's migration does: switching a FRESH file to WAL takes a lock, and
        // three connections doing it at once can get SQLITE_BUSY without the busy timeout applying. A file already
        // in WAL keeps it, so the connections the threads open below only add the function.
        assertEquals("äöü", text("SELECT lower('ÄÖÜ')"))
        val pool = Executors.newFixedThreadPool(3)
        try {
            val results = (1..6).map { pool.submit<String?> { text("SELECT lower('ÄÖÜ')") } }.map { it.get() }
            assertEquals(List(6) { "äöü" }, results)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `the migration driver without foreign keys has it too`() {
        val migration = SqliteDrivers.openFile(File(directory, "test.db").absolutePath, foreignKeys = false)
        try {
            val value =
                migration
                    .executeQuery(
                        null,
                        "SELECT lower('Ä')",
                        { cursor ->
                            cursor.next()
                            QueryResult.Value(cursor.getString(0))
                        },
                        0,
                    ).value
            assertEquals("ä", value)
        } finally {
            migration.close()
        }
    }
}
