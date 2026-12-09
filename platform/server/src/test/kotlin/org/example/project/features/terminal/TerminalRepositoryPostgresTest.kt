package org.example.project.features.terminal

import org.example.project.db.DatabaseEngine
import org.example.project.db.postgres.PostgresEngine
import org.example.project.db.testing.EmbeddedPostgresServer
import org.example.project.db.testing.ScratchDdl
import org.junit.jupiter.api.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals

/**
 * Runs [TerminalRepositoryContract] on PostgreSQL: a fresh embedded database per test with the
 * production-shaped schema from `:platform-pgcheck` (path from the `platform.pgSchema` system property).
 */
class TerminalRepositoryPostgresTest : TerminalRepositoryContract() {
    override fun newEngine(): DatabaseEngine {
        val dataSource = EmbeddedPostgresServer.newDatabase()
        val schema = File(requireNotNull(System.getProperty("platform.pgSchema")) { "platform.pgSchema is not set" })
        dataSource.connection.use { it.createStatement().execute(ScratchDdl.fromSq(schema)) }
        return PostgresEngine(dataSource)
    }

    @Test
    fun `two concurrent provisionings get two different client ids and both succeed`() {
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val futures =
                List(2) {
                    pool.submit<String> {
                        start.await()
                        write { repository.createUnbound(null, "CASHIER", true) }.clientId
                    }
                }
            start.countDown()
            val clientIds = futures.map { it.get(30, TimeUnit.SECONDS) }
            assertEquals(setOf("TER-001", "TER-002"), clientIds.toSet())
        } finally {
            pool.shutdownNow()
        }
    }
}
