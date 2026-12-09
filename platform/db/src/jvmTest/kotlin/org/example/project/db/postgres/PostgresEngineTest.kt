package org.example.project.db.postgres

import app.cash.sqldelight.db.QueryResult
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.example.project.db.DbErrorKind
import org.example.project.db.EngineKind
import org.example.project.db.Isolation
import org.example.project.db.LockKey
import org.example.project.db.UniqueKey
import org.example.project.db.testing.EmbeddedPostgresServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PostgresEngineTest {
    private val engine = PostgresEngine(EmbeddedPostgresServer.newDatabase())

    @AfterEach
    fun cleanUp() = engine.close()

    private fun exec(sql: String) {
        engine.driver.execute(null, sql, 0)
    }

    private fun text(sql: String): String =
        engine.driver
            .executeQuery(
                null,
                sql,
                { cursor ->
                    cursor.next()
                    QueryResult.Value(cursor.getString(0)!!)
                },
                0,
            ).value

    @Test
    fun `runIndependent commits and the row is visible to a later run`() {
        exec("CREATE TABLE ri(name TEXT)")
        runBlocking { engine.transactor.runIndependent { exec("INSERT INTO ri(name) VALUES ('A')") } }
        val seen = runBlocking { engine.transactor.run { text("SELECT COUNT(*) FROM ri") } }
        assertEquals("1", seen)
    }

    @Test
    fun `kind is POSTGRES`() = assertEquals(EngineKind.POSTGRES, engine.kind)

    @Test
    fun `a DataSource without stringtype unspecified is refused`() {
        val e = assertFailsWith<IllegalArgumentException> { PostgresEngine(EmbeddedPostgresServer.newDatabase(stringTypeUnspecified = false)) }
        assertTrue("stringtype=unspecified" in e.message!!)
    }

    @Test
    fun `a connection failure surfaces unchanged and is not reported as a stringtype problem`() {
        val unreachable =
            org.postgresql.ds.PGSimpleDataSource().apply {
                setURL("jdbc:postgresql://localhost:1/nope")
                stringType = "unspecified"
            }
        val e = assertFailsWith<Exception> { PostgresEngine(unreachable) }
        assertFalse(e is IllegalArgumentException)
        assertFalse("stringtype" in e.message.orEmpty())
    }

    @Test
    fun `isolation is applied to the transaction`() =
        runBlocking {
            assertEquals("serializable", engine.transactor.run(write = true, isolation = Isolation.SERIALIZABLE) { text("SHOW transaction_isolation") })
            assertEquals("repeatable read", engine.transactor.run(write = true, isolation = Isolation.REPEATABLE_READ) { text("SHOW transaction_isolation") })
            assertEquals("read committed", engine.transactor.run(write = true) { text("SHOW transaction_isolation") })
        }

    @Test
    fun `a failing block rolls back`() =
        runBlocking {
            exec("CREATE TABLE t (id SERIAL PRIMARY KEY, name TEXT)")
            assertFailsWith<IllegalStateException> {
                engine.transactor.run(write = true) {
                    exec("INSERT INTO t (name) VALUES ('a')")
                    error("boom")
                }
            }
            assertEquals("0", text("SELECT COUNT(*) FROM t"))
        }

    @Test
    fun `write lock blocks the same key until commit and not other keys`() =
        runBlocking {
            val held = CountDownLatch(1)
            val release = CountDownLatch(1)
            val committedAt = AtomicLong()
            val a =
                async(kotlinx.coroutines.Dispatchers.IO) {
                    engine.transactor.run(write = true) {
                        engine.writeLock.lock(LockKey(42, "test"))
                        held.countDown()
                        release.await(10, TimeUnit.SECONDS)
                    }
                    committedAt.set(System.nanoTime())
                }
            assertTrue(held.await(10, TimeUnit.SECONDS))
            val other =
                engine.transactor.run(write = true) {
                    engine.writeLock.lock(LockKey(43, "other"))
                    true
                }
            assertTrue(other)
            val blockedUntil = AtomicLong()
            val b =
                async(kotlinx.coroutines.Dispatchers.IO) {
                    engine.transactor.run(write = true) {
                        engine.writeLock.lock(LockKey(42, "test"))
                        blockedUntil.set(System.nanoTime())
                    }
                }
            Thread.sleep(500)
            assertFalse(b.isCompleted)
            release.countDown()
            a.await()
            b.await()
            assertTrue(blockedUntil.get() >= committedAt.get() - TimeUnit.MILLISECONDS.toNanos(50))
        }

    @Test
    fun `duplicate maps to UNIQUE_VIOLATION and matches the constraint case-insensitively`() {
        exec("CREATE TABLE t (id SERIAL PRIMARY KEY, name TEXT UNIQUE)")
        exec("INSERT INTO t (name) VALUES ('a')")
        val e = assertFailsWith<Exception> { exec("INSERT INTO t (name) VALUES ('a')") }
        assertEquals(DbErrorKind.UNIQUE_VIOLATION, PostgresErrors.kindOf(e))
        assertTrue(PostgresErrors.violates(e, UniqueKey("t", listOf("name"), "t_name_key")))
        assertTrue(PostgresErrors.violates(e, UniqueKey("t", listOf("name"), "T_NAME_KEY")))
        assertFalse(PostgresErrors.violates(e, UniqueKey("t", listOf("name"), "other_key")))
    }

    @Test
    fun `foreign key violation is classified`() {
        exec("CREATE TABLE p (id INT PRIMARY KEY)")
        exec("CREATE TABLE c (pid INT REFERENCES p(id))")
        val e = assertFailsWith<Exception> { exec("INSERT INTO c VALUES (1)") }
        assertEquals(DbErrorKind.FOREIGN_KEY_VIOLATION, PostgresErrors.kindOf(e))
    }

    @Test
    fun `lastInsertId returns the id the insert just generated`() {
        exec("CREATE TABLE g (id BIGSERIAL PRIMARY KEY, name TEXT)")
        val ids =
            runBlocking {
                engine.transactor.run(write = true) {
                    exec("INSERT INTO g (name) VALUES ('a')")
                    val first = engine.sql.lastInsertId()
                    exec("INSERT INTO g (name) VALUES ('b')")
                    first to engine.sql.lastInsertId()
                }
            }
        assertEquals(1L to 2L, ids)
        assertEquals("2", text("SELECT id FROM g WHERE name = 'b'"))
    }

    @Test
    fun `resyncIdSequence continues after an explicit id`() {
        exec("CREATE TABLE s (id SERIAL PRIMARY KEY, name TEXT)")
        exec("INSERT INTO s (id, name) VALUES (50, 'x')")
        engine.sql.resyncIdSequence("s", "id")
        exec("INSERT INTO s (name) VALUES ('y')")
        assertEquals("51", text("SELECT MAX(id) FROM s"))
    }

    @Test
    fun `resyncIdSequence never moves a sequence that is ahead of the largest id backwards`() {
        exec("CREATE TABLE s (id SERIAL PRIMARY KEY, name TEXT)")
        exec("INSERT INTO s (name) VALUES ('a'), ('b'), ('c')")
        exec("DELETE FROM s WHERE id = 3")
        engine.sql.resyncIdSequence("s", "id")
        exec("INSERT INTO s (name) VALUES ('d')")
        assertEquals("4", text("SELECT id FROM s WHERE name = 'd'"))
    }

    @Test
    fun `resyncIdSequence on an empty table lets the first generated id be 1`() {
        exec("CREATE TABLE s (id SERIAL PRIMARY KEY, name TEXT)")
        engine.sql.resyncIdSequence("s", "id")
        exec("INSERT INTO s (name) VALUES ('a')")
        assertEquals("1", text("SELECT id FROM s"))
    }

    @Test
    fun `resyncIdSequence refuses a column without a sequence`() {
        exec("CREATE TABLE n (id INT PRIMARY KEY)")
        val e = assertFailsWith<IllegalStateException> { engine.sql.resyncIdSequence("n", "id") }
        assertTrue("n.id" in e.message!!)
    }

    @Test
    fun `resyncIdSequence rejects unsafe identifiers`() {
        assertFailsWith<IllegalArgumentException> { engine.sql.resyncIdSequence("s; DROP TABLE s", "id") }
        assertFailsWith<IllegalArgumentException> { engine.sql.resyncIdSequence("s", "Id") }
    }

    private fun wrapped(state: String) = RuntimeException("outer", java.sql.SQLException("inner", state))

    @Test
    fun `foreign key states from Postgres and H2 are classified`() {
        assertEquals(DbErrorKind.FOREIGN_KEY_VIOLATION, PostgresErrors.kindOf(wrapped("23503")))
        assertEquals(DbErrorKind.FOREIGN_KEY_VIOLATION, PostgresErrors.kindOf(wrapped("23506")))
    }

    @Test
    fun `serialization failure and deadlock are SERIALIZATION_FAILURE, a lock timeout is BUSY`() {
        // 90131 is H2's "concurrent update", its serialization failure.
        listOf("40001", "40P01", "90131").forEach {
            assertEquals(DbErrorKind.SERIALIZATION_FAILURE, PostgresErrors.kindOf(wrapped(it)), it)
        }
        assertEquals(DbErrorKind.BUSY, PostgresErrors.kindOf(wrapped("55P03")))
        assertEquals(DbErrorKind.OTHER, PostgresErrors.kindOf(wrapped("42P01")))
    }

    @Test
    fun `a real serialization failure is classified as SERIALIZATION_FAILURE`() {
        exec("CREATE TABLE r (id INT PRIMARY KEY, v INT)")
        exec("INSERT INTO r VALUES (1, 0)")
        val failure =
            runBlocking {
                engine.transactor.run(write = true, isolation = Isolation.REPEATABLE_READ) {
                    text("SELECT v FROM r WHERE id = 1")
                    // A second connection commits a change to the row this snapshot has read.
                    kotlin.concurrent.thread { exec("UPDATE r SET v = 1 WHERE id = 1") }.join()
                    assertFailsWith<Exception> { exec("UPDATE r SET v = 2 WHERE id = 1") }
                }
            }
        assertEquals(DbErrorKind.SERIALIZATION_FAILURE, PostgresErrors.kindOf(failure))
    }

    @Test
    fun `isInTransaction is true inside run and runIndependent and false outside`() {
        assertFalse(engine.transactor.isInTransaction())
        assertTrue(runBlocking { engine.transactor.run { engine.transactor.isInTransaction() } })
        assertTrue(runBlocking { engine.transactor.runIndependent { engine.transactor.isInTransaction() } })
        assertFalse(engine.transactor.isInTransaction())
    }

    @Test
    fun `violates ignores constraint name case for synthetic H2 style errors`() {
        val e = RuntimeException("outer", java.sql.SQLException("Unique index or primary key violation: \"T_NAME_KEY\"", "23505"))
        assertEquals(DbErrorKind.UNIQUE_VIOLATION, PostgresErrors.kindOf(e))
        assertTrue(PostgresErrors.violates(e, UniqueKey("t", listOf("name"), "t_name_key")))
    }
}
