package org.example.project.database

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.runBlocking
import org.example.project.db.postgres.PostgresEngine
import org.example.project.db.testing.EmbeddedPostgresServer
import org.example.project.testutils.TestDb
import org.example.project.testutils.TestDbHandle
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Step 5, S6/T3: `TestDb` builds its pool through `DatabasePool`, auto-commit true (the engine's contract). Pins what a write
 * does inside and outside `Transactor.run`, and what an auto-commit-false pool (production's YAML today) does instead.
 */
@Tag("testdb")
class PoolAutoCommitTest {
    private lateinit var db: TestDbHandle

    @BeforeEach
    fun setUp() {
        db = TestDb.newDatabase()
        db.dataSource.connection.use { c ->
            c.autoCommit = true
            c.createStatement().execute("CREATE TABLE pool_probe (id int PRIMARY KEY, v text)")
        }
    }

    @AfterEach
    fun tearDown() = db.close()

    private fun count(): Int =
        db.dataSource.connection.use { c ->
            c.createStatement().executeQuery("SELECT count(*) FROM pool_probe").use {
                it.next()
                it.getInt(1)
            }
        }

    private fun insertViaDriver(id: Int) {
        db.engine.driver
            .execute(null, "INSERT INTO pool_probe(id, v) VALUES ($id, 'x')", 0)
            .value
    }

    @Test
    fun `the test pool is auto-commit, the engine's contract`() {
        db.dataSource.connection.use { assertTrue(it.autoCommit) }
    }

    @Test
    fun `a write inside tx run commits and is visible from another connection`() =
        runBlocking {
            db.engine.transactor.run(write = true) { insertViaDriver(1) }

            assertEquals(1, count())
        }

    @Test
    fun `a failing tx run rolls its write back`() =
        runBlocking {
            runCatching {
                db.engine.transactor.run(write = true) {
                    insertViaDriver(2)
                    error("boom")
                }
            }

            assertEquals(0, count())
        }

    @Test
    fun `a write outside tx run on the auto-commit pool commits immediately`() {
        insertViaDriver(3)

        assertEquals(1, count())
    }

    /**
     * Spike result (S6/T3): production's `isAutoCommit: false` cannot be the engine's pool setting. SQLDelight's JDBC
     * driver throws on the first `tx.run` ("Expected autoCommit to be true by default"), and a write outside `tx.run`
     * is silently rolled back when the connection returns to the pool. T8 therefore sets auto-commit true.
     */
    @Test
    fun `an auto-commit false pool breaks tx run loudly and loses a write outside tx run silently`() {
        val ds = EmbeddedPostgresServer.newDatabase()
        try {
            ds.connection.use { it.createStatement().execute("CREATE TABLE pool_probe (id int PRIMARY KEY, v text)") }
            val pool = HikariDataSource(DatabasePool.configure(HikariConfig().apply { dataSource = ds }, autoCommit = false))
            pool.use {
                PostgresEngine(it).use { engine ->
                    val loud = runCatching { runBlocking { engine.transactor.run(write = true) { 1 } } }.exceptionOrNull()
                    assertTrue("autoCommit" in loud?.message.orEmpty(), "tx.run failure: $loud")

                    engine.driver.execute(null, "INSERT INTO pool_probe(id, v) VALUES (9, 'x')", 0).value
                    val rows =
                        ds.connection.use { c ->
                            c.createStatement().executeQuery("SELECT count(*) FROM pool_probe").use {
                                it.next()
                                it.getInt(1)
                            }
                        }
                    assertEquals(0, rows)
                }
            }
        } finally {
            EmbeddedPostgresServer.dropDatabase(ds)
        }
    }
}
