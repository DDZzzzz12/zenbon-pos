package org.example.project.core.config

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.example.project.core.locks.PlatformLocks
import org.example.project.db.DatabaseEngine
import org.example.project.db.postgres.PostgresEngine
import org.example.project.db.testing.EmbeddedPostgresServer
import org.example.project.db.testing.ScratchDdl
import org.example.project.features.setup.data.repository.ConfigurationRepositoryImpl
import org.example.project.features.setup.database.tables.ConfigKey
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals

/**
 * The order-rotation cursor is serialised by `PlatformLocks.ORDER_ROTATION_CURSOR` (an advisory lock held to
 * the end of the transaction), taken first by `getOrderRotationCursor` and `setOrderRotationCursor`. Two
 * transactions doing the manager's read-modify-write must therefore not interleave: the second sees the
 * first's committed value. Postgres only: the lock is a no-op on SQLite, whose writes are fully serialised.
 */
class RotationCursorLockPostgresTest {
    private lateinit var engine: DatabaseEngine
    private lateinit var repository: ConfigurationRepositoryImpl

    @BeforeEach
    fun setUp() {
        val dataSource = EmbeddedPostgresServer.newDatabase()
        val schema = File(requireNotNull(System.getProperty("platform.pgSchema")) { "platform.pgSchema is not set" })
        dataSource.connection.use { it.createStatement().execute(ScratchDdl.fromSq(schema)) }
        engine = PostgresEngine(dataSource)
        repository = ConfigurationRepositoryImpl(engine, emptyList())
        write {
            engine.driver.execute(
                null,
                "INSERT INTO shop_info (shop_id, shop_name, shop_address, shop_city, zip_code, shop_country, shop_phone, create_at) " +
                    "VALUES (1, 'Shop 1', 'Street 1', 'Berlin', 10115, 'DE', '030', '2026-11-05 08:00:00')",
                0,
            )
            repository.setSetting(1, ConfigKey.ORDER_ROTATION_CURSOR, cursorJson(""))
        }
    }

    @AfterEach
    fun tearDown() {
        engine.close()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun cursorJson(ids: String) = """{"lastAssignedEmployeeId":"$ids"}"""

    private fun cursor(): String =
        write {
            (repository.getSetting(1, ConfigKey.ORDER_ROTATION_CURSOR.key) as JsonObject)["lastAssignedEmployeeId"]
                ?.jsonPrimitive
                ?.contentOrNull
                .orEmpty()
        }

    @Test
    fun `two concurrent cursor read-modify-writes do not lose an update`() {
        val start = CountDownLatch(1)
        val bothRead = CountDownLatch(2)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val futures =
                listOf("A", "B").map { id ->
                    pool.submit {
                        start.await()
                        write {
                            engine.writeLock.lock(PlatformLocks.ORDER_ROTATION_CURSOR)
                            val current =
                                (repository.getSetting(1, ConfigKey.ORDER_ROTATION_CURSOR.key) as JsonObject)["lastAssignedEmployeeId"]
                                    ?.jsonPrimitive
                                    ?.contentOrNull
                                    .orEmpty()
                            // Without the lock both threads read here and then pass the latch together; with it
                            // the second one is still waiting for the lock, so the first gives up after a moment.
                            bothRead.countDown()
                            bothRead.await(1, TimeUnit.SECONDS)
                            repository.setSetting(1, ConfigKey.ORDER_ROTATION_CURSOR, cursorJson(current + id))
                        }
                    }
                }
            start.countDown()
            futures.forEach { it.get(30, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }

        val result = cursor()
        assertEquals(2, result.length, "the second writer must have seen the first one's value, got '$result'")
        assertEquals(setOf('A', 'B'), result.toSet())
    }
}
