package org.example.project.db.sqlite

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlSchema
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.example.project.db.DbErrorKind
import org.example.project.db.EngineKind
import org.example.project.db.UniqueKey
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SqliteEngineTest {
    private val directory: File = Files.createTempDirectory("db-sqlite").toFile()
    private val driver: SqlDriver = SqliteDrivers.openFile(File(directory, "test.db").absolutePath)
    private val engine = SqliteEngine(driver)

    @AfterEach
    fun cleanUp() {
        driver.close()
        directory.deleteRecursively()
    }

    private fun exec(sql: String) {
        driver.execute(null, sql, 0)
    }

    private fun scalar(sql: String): Long =
        driver
            .executeQuery(
                null,
                sql,
                { cursor ->
                    cursor.next()
                    QueryResult.Value(cursor.getLong(0)!!)
                },
                0,
            ).value

    private fun schema(
        version: Long,
        vararg ddl: String,
    ): SqlSchema<QueryResult.Value<Unit>> =
        object : SqlSchema<QueryResult.Value<Unit>> {
            override val version: Long = version

            override fun create(driver: SqlDriver): QueryResult.Value<Unit> {
                ddl.forEach { driver.execute(null, it, 0) }
                return QueryResult.Unit
            }

            override fun migrate(
                driver: SqlDriver,
                oldVersion: Long,
                newVersion: Long,
                vararg callbacks: app.cash.sqldelight.db.AfterVersion,
            ): QueryResult.Value<Unit> = QueryResult.Unit
        }

    @Test
    fun `engine reports SQLITE and pragmas are applied`() {
        assertEquals(EngineKind.SQLITE, engine.kind)
        assertEquals(1L, scalar("PRAGMA foreign_keys"))
        assertEquals(5000L, scalar("PRAGMA busy_timeout"))
        assertEquals(2L, scalar("PRAGMA synchronous"))
    }

    @Test
    fun `a write transaction nested on the same thread is refused without committing the outer work`() {
        exec("CREATE TABLE t(name TEXT)")
        val tx = SqliteTransactor(driver)
        val refusal =
            runCatching {
                tx.runOnCurrentThread(write = false) {
                    exec("INSERT INTO t(name) VALUES ('Outer')")
                    tx.runOnCurrentThread(write = true) { }
                }
            }.exceptionOrNull()
        assertEquals("A write transaction cannot be nested in another transaction on the same thread", refusal?.message)
        assertEquals(0L, scalar("SELECT COUNT(*) FROM t"))
    }

    @Test
    fun `runIndependent commits and the row is visible to a later run`() {
        exec("CREATE TABLE t(name TEXT)")
        runBlocking { engine.transactor.runIndependent { exec("INSERT INTO t(name) VALUES ('A')") } }
        val seen = runBlocking { engine.transactor.run { scalar("SELECT COUNT(*) FROM t") } }
        assertEquals(1L, seen)
    }

    @Test
    fun `isInTransaction is true inside run and runIndependent and false outside`() {
        assertFalse(engine.transactor.isInTransaction())
        assertTrue(runBlocking { engine.transactor.run { engine.transactor.isInTransaction() } })
        assertTrue(runBlocking { engine.transactor.runIndependent { engine.transactor.isInTransaction() } })
        assertFalse(engine.transactor.isInTransaction())
    }

    @Test
    fun `runIndependent inside an open transaction on the same thread is refused`() {
        exec("CREATE TABLE t(name TEXT)")
        val refusal =
            assertThrows<IllegalStateException> {
                runBlocking {
                    engine.transactor.run(write = true) {
                        exec("INSERT INTO t(name) VALUES ('Outer')")
                        runBlocking { engine.transactor.runIndependent { exec("INSERT INTO t(name) VALUES ('Inner')") } }
                    }
                }
            }
        assertEquals("runIndependent called inside an open SQLite transaction", refusal.message)
        assertEquals(0L, scalar("SELECT COUNT(*) FROM t"))
    }

    @Test
    fun `lastInsertId returns the id the insert just generated`() {
        exec("CREATE TABLE g(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT)")
        val ids =
            runBlocking {
                engine.transactor.run(write = true) {
                    exec("INSERT INTO g(name) VALUES ('a')")
                    val first = engine.sql.lastInsertId()
                    exec("INSERT INTO g(name) VALUES ('b')")
                    first to engine.sql.lastInsertId()
                }
            }
        assertEquals(1L to 2L, ids)
        assertEquals(2L, scalar("SELECT id FROM g WHERE name = 'b'"))
    }

    @Test
    fun `the JVM write lock refuses a driver other than PooledSqliteDriver`() {
        val other =
            Proxy.newProxyInstance(SqlDriver::class.java.classLoader, arrayOf(SqlDriver::class.java)) { _, method, _ ->
                error("unexpected call: ${method.name}")
            } as SqlDriver
        val e = assertFailsWith<IllegalStateException> { other.lockForWriting(nested = false) }
        assertTrue(e.message?.startsWith("SqliteTransactor needs a PooledSqliteDriver on the JVM") == true)
    }

    @Test
    fun `8 concurrent write transactions each incrementing one counter row end at 8`() {
        exec("CREATE TABLE counter(id INTEGER PRIMARY KEY, n INTEGER NOT NULL)")
        exec("INSERT INTO counter VALUES (1, 0)")
        runBlocking {
            (1..8)
                .map {
                    async(Dispatchers.Default) {
                        engine.transactor.run(write = true) {
                            val n = scalar("SELECT n FROM counter WHERE id = 1")
                            Thread.sleep(20)
                            exec("UPDATE counter SET n = ${n + 1} WHERE id = 1")
                        }
                    }
                }.awaitAll()
        }
        assertEquals(8L, scalar("SELECT n FROM counter"))
    }

    @Test
    fun `errors classify a duplicate insert and match the unique key`() {
        exec("CREATE TABLE t(name TEXT UNIQUE)")
        exec("INSERT INTO t VALUES ('a')")
        val e = runCatching { exec("INSERT INTO t VALUES ('a')") }.exceptionOrNull()!!
        assertEquals(DbErrorKind.UNIQUE_VIOLATION, engine.errors.kindOf(e))
        assertTrue(engine.errors.violates(e, UniqueKey("t", listOf("name"), "t_name_unique")))
        assertFalse(engine.errors.violates(e, UniqueKey("t", listOf("other"), "x")))
    }

    @Test
    fun `errors classify a missing foreign key parent`() {
        exec("CREATE TABLE parent(id INTEGER PRIMARY KEY)")
        exec("CREATE TABLE child(parent_id INTEGER REFERENCES parent(id))")
        val e = runCatching { exec("INSERT INTO child VALUES (99)") }.exceptionOrNull()!!
        assertEquals(DbErrorKind.FOREIGN_KEY_VIOLATION, engine.errors.kindOf(e))
        assertEquals(DbErrorKind.OTHER, engine.errors.kindOf(IllegalStateException("x")))
    }

    @Test
    fun `migrator creates the schema on an empty file and is a no-op at the same version`() {
        val schemas = listOf(schema(1, "CREATE TABLE a(id INTEGER)"), schema(1, "CREATE TABLE b(id INTEGER)"))
        SqliteSchemaMigrator.ensure(driver, 133, schemas)
        assertEquals(133L, scalar("PRAGMA user_version"))
        assertEquals(2L, scalar("SELECT COUNT(*) FROM sqlite_master WHERE name IN ('a','b')"))
        SqliteSchemaMigrator.ensure(driver, 133, schemas)
        assertEquals(133L, scalar("PRAGMA user_version"))
    }

    @Test
    fun `migrator refuses a file at another version naming both`() {
        exec("PRAGMA user_version = 132")
        val e =
            assertFailsWith<IllegalStateException> {
                SqliteSchemaMigrator.ensure(driver, 133, listOf(schema(1, "CREATE TABLE a(id INTEGER)")))
            }
        assertTrue(e.message!!.contains("132") && e.message!!.contains("133"))
        assertNull(runCatching { scalar("SELECT 1 FROM a") }.getOrNull())
    }

    /** The Android factory refuses an upgrade or downgrade with the same text, built by the shared function. */
    @Test
    fun `the version refusal names both versions and is the text the migrator throws`() {
        assertEquals(
            "Database is at schema version 132 but this build expects 133",
            SqliteSchemaMigrator.versionRefusal(current = 132, expected = 133),
        )
        exec("PRAGMA user_version = 132")
        val e = assertFailsWith<IllegalStateException> { SqliteSchemaMigrator.ensure(driver, 133, emptyList()) }
        assertEquals(SqliteSchemaMigrator.versionRefusal(current = 132, expected = 133), e.message)
    }

    @Test
    fun `errors match Android style messages with a code suffix`() {
        val single = Exception("UNIQUE constraint failed: t.name (code 2067 SQLITE_CONSTRAINT_UNIQUE)")
        assertEquals(DbErrorKind.UNIQUE_VIOLATION, engine.errors.kindOf(single))
        assertTrue(engine.errors.violates(single, UniqueKey("t", listOf("name"), "x")))
        assertFalse(engine.errors.violates(single, UniqueKey("t", listOf("other"), "x")))
        val two = RuntimeException("wrapped", Exception("UNIQUE constraint failed: t.a, t.b (code 2067 SQLITE_CONSTRAINT_UNIQUE)"))
        assertTrue(engine.errors.violates(two, UniqueKey("t", listOf("a", "b"), "x")))
    }

    @Test
    fun `migrator is atomic when a later schema fails`() {
        val failing =
            object : SqlSchema<QueryResult.Value<Unit>> by schema(1) {
                override fun create(driver: SqlDriver): QueryResult.Value<Unit> = error("boom")
            }
        assertFailsWith<IllegalStateException> {
            SqliteSchemaMigrator.ensure(driver, 133, listOf(schema(1, "CREATE TABLE a(id INTEGER)"), failing))
        }
        assertEquals(0L, scalar("SELECT COUNT(*) FROM sqlite_master WHERE name = 'a'"))
        assertEquals(0L, scalar("PRAGMA user_version"))
    }
}
