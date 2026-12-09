package org.example.project.features.setup

import org.example.project.db.DatabaseEngine
import org.example.project.db.postgres.PostgresEngine
import org.example.project.db.testing.EmbeddedPostgresServer
import org.example.project.db.testing.ScratchDdl
import org.example.project.features.setup.database.tables.ConfigKey
import org.junit.jupiter.api.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals

/**
 * Runs [ConfigurationRepositoryContract] on PostgreSQL: a fresh embedded database per test with the
 * production-shaped schema from `:platform-pgcheck` (path from the `platform.pgSchema` system property).
 */
class ConfigurationRepositoryPostgresTest : ConfigurationRepositoryContract() {
    override fun newEngine(): DatabaseEngine {
        val dataSource = EmbeddedPostgresServer.newDatabase()
        val schema = File(requireNotNull(System.getProperty("platform.pgSchema")) { "platform.pgSchema is not set" })
        dataSource.connection.use { it.createStatement().execute(ScratchDdl.fromSq(schema)) }
        return PostgresEngine(dataSource)
    }

    /** Runs [block] on two threads released together, each in its own write transaction; both must succeed. */
    private fun concurrently(block: () -> Unit) {
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val futures =
                List(2) {
                    pool.submit {
                        start.await()
                        write(block)
                    }
                }
            start.countDown()
            futures.forEach { it.get(30, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `two concurrent first setSetting calls both succeed and leave one row`() {
        concurrently { repository.setSetting(1, ConfigKey.API_DOCS_ENABLED, "true") }

        assertEquals(1L, rowCount())
        assertEquals("true", write { repository.getSettingAsString(1, ConfigKey.API_DOCS_ENABLED.key) })
    }

    @Test
    fun `two concurrent initializeDefaults calls both succeed and leave one row per key`() {
        concurrently { repository.initializeDefaults(1) }

        assertEquals(ConfigKey.entries.size.toLong(), rowCount())
    }
}
