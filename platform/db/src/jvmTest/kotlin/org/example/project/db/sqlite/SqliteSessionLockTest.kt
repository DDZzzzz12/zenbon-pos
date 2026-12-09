package org.example.project.db.sqlite

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import kotlinx.coroutines.runBlocking
import org.example.project.db.LockKey
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * [org.example.project.db.WriteLock.withSessionLock] on SQLite is a no-op: it runs the block, whose write transactions
 * are already serialised by `BEGIN IMMEDIATE`, returns its value and lets its failure through.
 */
class SqliteSessionLockTest {
    private val directory: File = Files.createTempDirectory("db-sqlite-session").toFile()
    private val driver: SqlDriver = SqliteDrivers.openFile(File(directory, "test.db").absolutePath)
    private val engine = SqliteEngine(driver)
    private val key = LockKey(777_001L, "test.session")

    @AfterEach
    fun cleanUp() {
        driver.close()
        directory.deleteRecursively()
    }

    @Test
    fun `the block runs with its transactions and its value is returned`() =
        runBlocking {
            driver.execute(null, "CREATE TABLE t (id INTEGER)", 0)
            val count =
                engine.writeLock.withSessionLock(key) {
                    engine.transactor.run(write = true) { driver.execute(null, "INSERT INTO t VALUES (1)", 0) }
                    engine.transactor.run(write = true) {
                        engine.writeLock.lock(key)
                        driver
                            .executeQuery(
                                null,
                                "SELECT COUNT(*) FROM t",
                                { cursor ->
                                    cursor.next()
                                    QueryResult.Value(cursor.getLong(0)!!)
                                },
                                0,
                            ).value
                    }
                }
            assertEquals(1L, count)
        }

    @Test
    fun `a failing block's exception passes through and the key can be taken again`() =
        runBlocking {
            assertFailsWith<IllegalStateException> { engine.writeLock.withSessionLock(key) { error("boom") } }
            assertEquals("ok", engine.writeLock.withSessionLock(key) { "ok" })
        }
}
