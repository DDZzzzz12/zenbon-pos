package org.example.project.db.sqlite

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The server's SQLite driver keeps its connections open, so a commit is one WAL append instead of a checkpoint
 * and a WAL delete (what SQLDelight's `JdbcSqliteDriver` did on every transaction end, 7-9 times per till request).
 */
class PooledSqliteDriverTest {
    private val directory: File = Files.createTempDirectory("db-sqlite-pool").toFile()
    private val file = File(directory, "test.db")
    private val driver = SqliteDrivers.openFile(file.absolutePath) as PooledSqliteDriver
    private val engine = SqliteEngine(driver)
    private val wal = File(file.path + "-wal")

    @AfterEach
    fun cleanUp() {
        driver.close()
        directory.deleteRecursively()
    }

    private fun write(value: Int) = runBlocking { engine.transactor.run(write = true) { driver.execute(null, "INSERT INTO t VALUES ($value)", 0) } }

    private fun count(): Long =
        driver
            .executeQuery(
                null,
                "SELECT count(*) FROM t",
                { c ->
                    app.cash.sqldelight.db.QueryResult
                        .Value(if (c.next().value) c.getLong(0)!! else 0L)
                },
                0,
            ).value

    @Test
    fun `the WAL survives a committed write transaction instead of being checkpointed and deleted`() {
        driver.execute(null, "CREATE TABLE t(v INTEGER NOT NULL)", 0)
        write(1)
        assertTrue(wal.isFile, "the WAL must still exist after the commit: no checkpoint-on-close per transaction")
        assertTrue(wal.length() > 0, "the commit went into the WAL")
        assertEquals(1L, count())
    }

    @Test
    fun `sequential transactions and statements reuse one connection`() {
        driver.execute(null, "CREATE TABLE t(v INTEGER NOT NULL)", 0)
        repeat(20) { write(it) }
        repeat(5) { count() }
        assertEquals(1, driver.openConnections())
        assertEquals(20L, count())
    }

    @Test
    fun `concurrent write transactions each get their own connection and all commit`() {
        driver.execute(null, "CREATE TABLE t(v INTEGER NOT NULL)", 0)
        runBlocking { (1..8).map { async(Dispatchers.Default) { write(it) } }.awaitAll() }
        assertEquals(8L, count())
        assertTrue(driver.openConnections() in 1..8, "at most one connection per concurrent transaction")
    }

    @Test
    fun `a rolled back transaction returns its connection and leaves no row`() {
        driver.execute(null, "CREATE TABLE t(v INTEGER NOT NULL)", 0)
        runCatching {
            runBlocking {
                engine.transactor.run(write = true) {
                    driver.execute(null, "INSERT INTO t VALUES (1)", 0)
                    error("boom")
                }
            }
        }
        assertEquals(0L, count())
        write(2)
        assertEquals(1L, count())
        assertEquals(1, driver.openConnections())
    }

    @Test
    fun `close closes every connection, so the last close checkpoints and removes the WAL`() {
        driver.execute(null, "CREATE TABLE t(v INTEGER NOT NULL)", 0)
        write(1)
        driver.close()
        assertEquals(0, driver.openConnections())
        assertFalse(wal.exists(), "with every connection closed SQLite checkpoints and deletes the WAL")
        val reopened = SqliteDrivers.openFile(file.absolutePath)
        try {
            val n =
                reopened
                    .executeQuery(
                        null,
                        "SELECT count(*) FROM t",
                        { c ->
                            app.cash.sqldelight.db.QueryResult
                                .Value(if (c.next().value) c.getLong(0)!! else 0L)
                        },
                        0,
                    ).value
            assertEquals(1L, n, "the committed row is in the main file")
        } finally {
            reopened.close()
        }
    }
}
