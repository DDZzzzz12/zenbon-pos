package org.example.project.infrastructure.di

import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.stopKoin
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The scheduler's tick thread stops with its Koin graph.
 *
 * Without it every `testDbApp` left a live daemon thread named `Scheduler` whose task still referenced the
 * whole application (repositories, pools, executors), so the test JVM's heap grew with the class count and
 * `testDbTest` needed `forkEvery`.
 */
@Tag("testdb")
class SchedulerEngineShutdownTest {
    @Test
    fun `stopKoin stops the scheduler tick thread`() =
        testDbApp { _, _ ->
            assertTrue(liveSchedulerThreads() >= 1, "the scheduler ticks while its graph is up")

            stopKoin()

            assertEquals(0, liveSchedulerThreads(), "scheduler threads alive after stopKoin")
        }

    private fun liveSchedulerThreads(): Int = Thread.getAllStackTraces().keys.count { it.name == "Scheduler" && it.isAlive }
}
