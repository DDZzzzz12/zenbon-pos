package org.example.project.features.terminal

import kotlinx.datetime.LocalDateTime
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
 * Runs [TerminalPairingCodeRepositoryContract] on PostgreSQL: a fresh embedded database per test with the
 * production-shaped schema from `:platform-pgcheck` (path from the `platform.pgSchema` system property).
 */
class TerminalPairingCodeRepositoryPostgresTest : TerminalPairingCodeRepositoryContract() {
    override fun newEngine(): DatabaseEngine {
        val dataSource = EmbeddedPostgresServer.newDatabase()
        val schema = File(requireNotNull(System.getProperty("platform.pgSchema")) { "platform.pgSchema is not set" })
        dataSource.connection.use { it.createStatement().execute(ScratchDdl.fromSq(schema)) }
        return PostgresEngine(dataSource)
    }

    @Test
    fun `two concurrent redemptions of one code consume it exactly once`() {
        val terminal = seedTerminal("TER-001")
        val now = LocalDateTime(2026, 11, 5, 12, 0, 0, 0)
        val code = write { repository.create(terminal, "700000", LocalDateTime(2026, 11, 5, 13, 0, 0, 0), null) }

        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val futures =
                List(2) {
                    pool.submit<Boolean> {
                        start.await()
                        write { repository.markConsumed(code.id, now) }
                    }
                }
            start.countDown()
            val results = futures.map { it.get(30, TimeUnit.SECONDS) }
            assertEquals(1, results.count { it })
        } finally {
            pool.shutdownNow()
        }
    }
}
