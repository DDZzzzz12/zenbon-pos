package org.example.project.infrastructure.di

import org.example.project.features.tse.data.service.TsePendingSweeper
import org.example.project.features.tse.data.service.TseSigningRetryService
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import org.koin.core.context.stopKoin
import java.util.concurrent.ScheduledExecutorService
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The two eager TSE background workers of the production graph stop with their Koin graph.
 *
 * Without it every `testApp` left a [TsePendingSweeper] and a [TseSigningRetryService] running on
 * their own threads, and a leaked one later swept or drained the database of whichever test had
 * connected last (the `SilentRollbackPostgresTest` flake). The workers' executors are
 * private, so they are read reflectively.
 */
@Tag("testdb")
class TseBackgroundWorkerShutdownTest {
    @Test
    fun `stopKoin shuts down the TSE retry worker and the pending sweeper`() =
        testDbApp { _, _ ->
            val retry = GlobalContext.get().get<TseSigningRetryService>()
            val sweeper = GlobalContext.get().get<TsePendingSweeper>()
            assertFalse(executorOf(retry, "retryExecutor").isShutdown, "the retry worker runs while its graph is up")
            assertFalse(executorOf(sweeper, "sweepExecutor").isShutdown, "the sweeper runs while its graph is up")

            stopKoin()

            assertTrue(executorOf(retry, "retryExecutor").isShutdown, "the retry worker's executor after stopKoin")
            assertTrue(executorOf(sweeper, "sweepExecutor").isShutdown, "the sweeper's executor after stopKoin")
        }

    private fun executorOf(
        worker: Any,
        field: String,
    ): ScheduledExecutorService =
        worker.javaClass.getDeclaredField(field).let {
            it.isAccessible = true
            it.get(worker) as ScheduledExecutorService
        }
}
