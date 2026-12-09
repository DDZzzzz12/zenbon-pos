package org.example.project.features.scheduler

import org.example.project.features.scheduler.domain.repository.JobExecutionRepository
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * A [JobExecutionRepository] that widens the dispatch race window: the first `hasRunningFor` call reads,
 * then holds its transaction open until a second call has read too, or [holdMillis] has passed. Without
 * a lock both dispatchers therefore read "nothing running" before either inserts; with the lock the
 * second cannot read until the first has committed, so the first waits the full hold.
 */
class GatedJobExecutions(
    private val delegate: JobExecutionRepository,
    private val holdMillis: Long,
) : JobExecutionRepository by delegate {
    private val calls = AtomicInteger()

    /** Counted down once the first dispatcher has read. */
    val firstRead = CountDownLatch(1)
    private val secondRead = CountDownLatch(1)

    @Volatile
    var firstReadAtNanos: Long = 0L
        private set

    @Volatile
    var secondReadAtNanos: Long = 0L
        private set

    override fun hasRunningFor(jobId: UUID): Boolean {
        val running = delegate.hasRunningFor(jobId)
        when (calls.incrementAndGet()) {
            1 -> {
                firstReadAtNanos = System.nanoTime()
                firstRead.countDown()
                secondRead.await(holdMillis, TimeUnit.MILLISECONDS)
            }
            2 -> {
                secondReadAtNanos = System.nanoTime()
                secondRead.countDown()
            }
        }
        return running
    }

    /** Milliseconds between the first and the second dispatcher's read. */
    fun millisBetweenReads(): Long = TimeUnit.NANOSECONDS.toMillis(secondReadAtNanos - firstReadAtNanos)
}
