package org.example.project.features.scheduler.data.service

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.enums.scheduler.JobStatus
import org.example.project.core.domain.enums.scheduler.TriggerSource
import org.example.project.core.domain.enums.setting.RestoredPathSetting
import org.example.project.core.error.PosErrorCode
import org.example.project.core.locks.PlatformLocks
import org.example.project.db.Isolation
import org.example.project.db.Transactor
import org.example.project.db.WriteLock
import org.example.project.features.scheduler.domain.models.JobExecution
import org.example.project.features.scheduler.domain.models.ScheduledJob
import org.example.project.features.scheduler.domain.repository.JobExecutionRepository
import org.example.project.features.scheduler.domain.repository.ScheduledJobRepository
import org.example.project.features.scheduler.domain.service.JobPartiallyFailedException
import org.example.project.features.scheduler.domain.service.ScheduledJobExecutor
import org.example.project.infrastructure.errors.PosException
import org.example.project.utils.TestOnlyApi
import org.slf4j.LoggerFactory
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs the scheduled jobs: a tick every [TICK_INTERVAL_SECONDS] dispatches each due job. Every database
 * step is its own [tx] transaction (the repositories never open one); the executor itself runs outside
 * any transaction. [writeLock] serialises the scheduled dispatch (see [claimScheduledRun]).
 */
class SchedulerEngine(
    private val jobRepo: ScheduledJobRepository,
    private val execRepo: JobExecutionRepository,
    private val executors: List<ScheduledJobExecutor>,
    private val tx: Transactor,
    private val writeLock: WriteLock,
    private val calculator: NextRunCalculator = NextRunCalculator(),
    private val clock: () -> Instant = { Instant.now() },
    /**
     * The restored folder paths currently awaiting review (see `RestoredPathSetting`). A job whose
     * executor writes to one of them is skipped on schedule and refused on "run now".
     */
    private val pendingRestoredPaths: suspend () -> Set<RestoredPathSetting> = { emptySet() },
) {
    private val logger = LoggerFactory.getLogger(SchedulerEngine::class.java)

    private val tickExecutor =
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "Scheduler").apply { isDaemon = true }
        }
    private val coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val isRunning = AtomicBoolean(false)
    private var scheduledFuture: ScheduledFuture<*>? = null

    companion object {
        const val TICK_INTERVAL_SECONDS = 30L
        const val INITIAL_DELAY_SECONDS = 20L
    }

    @OptIn(TestOnlyApi::class)
    fun start() {
        if (isRunning.getAndSet(true)) {
            logger.warn("SchedulerEngine already running")
            return
        }
        runBlocking { recoverOrphans() }
        scheduledFuture =
            tickExecutor.scheduleAtFixedRate(
                { safeTick() },
                INITIAL_DELAY_SECONDS,
                TICK_INTERVAL_SECONDS,
                TimeUnit.SECONDS,
            )
        logger.info("SchedulerEngine started (tick=${TICK_INTERVAL_SECONDS}s)")
    }

    fun shutdown() {
        try {
            isRunning.set(false)
            scheduledFuture?.cancel(false)
            tickExecutor.shutdown()
            if (!tickExecutor.awaitTermination(5, TimeUnit.SECONDS)) tickExecutor.shutdownNow()
            logger.info("SchedulerEngine shut down")
        } catch (e: InterruptedException) {
            tickExecutor.shutdownNow()
            Thread.currentThread().interrupt()
        }
    }

    /** Manual trigger path. Records last run/status but does NOT advance next_run_at. Returns the final execution row. */
    suspend fun runNow(job: ScheduledJob): JobExecution {
        val blocked = blockedRestoredPaths(job)
        if (blocked.isNotEmpty()) {
            throw PosException(
                PosErrorCode.RESTORED_PATHS_NEED_REVIEW,
                HttpStatusCode.Conflict,
                "Job ${job.name} (${job.type}) writes to restored paths that await review: $blocked. " +
                    "Review them via /api/v1/backup/restored-paths first.",
            )
        }
        val started = clock()
        val running =
            tx.run(write = true) {
                // Same lock as the scheduled dispatch, so a manual run and a tick cannot both see "nothing running".
                writeLock.lock(PlatformLocks.SCHEDULER_DISPATCH)
                if (execRepo.hasRunningFor(job.id)) {
                    throw PosException(
                        PosErrorCode.SCHEDULED_JOB_ALREADY_RUNNING,
                        HttpStatusCode.Conflict,
                        "Job ${job.name} (${job.type}) is already running",
                    )
                }
                execRepo.insertRunning(job.id, TriggerSource.MANUAL, started)
            }
        return runAndRecord(job, running, advanceSchedule = false)
    }

    // ---------- internals ----------

    @OptIn(TestOnlyApi::class)
    private fun safeTick() {
        try {
            runBlocking { processDueJobs() }
        } catch (e: Throwable) {
            logger.error("tick loop failure", e)
        }
    }

    /** Exposed for testing. Queries due jobs and dispatches each one. */
    @TestOnlyApi
    suspend fun processDueJobs() {
        val dueJobs = tx.run { jobRepo.findDue(clock()) }
        dueJobs.forEach { job ->
            coroutineScope.launch { handleScheduledJob(job) }
        }
    }

    private suspend fun handleScheduledJob(job: ScheduledJob) {
        val now = clock()
        val blocked = blockedRestoredPaths(job)
        if (blocked.isNotEmpty()) {
            skipForRestoredPaths(job, blocked, now)
            return
        }
        // READ COMMITTED explicitly: after waiting on the lock, each statement must see what the previous
        // lock holder committed (a REPEATABLE_READ snapshot taken before the wait would not).
        val claim = tx.run(write = true, isolation = Isolation.READ_COMMITTED) { claimScheduledRun(job, now) }
        when (claim) {
            is ScheduledRunClaim.Started -> runAndRecord(job, claim.execution, advanceSchedule = true)
            ScheduledRunClaim.Overlapping -> advanceNextRun(job, JobStatus.SKIPPED)
            ScheduledRunClaim.AlreadyHandled ->
                logger.debug("job {} ({}) was already dispatched by another tick; nothing to do", job.id, job.type)
        }
    }

    /**
     * Inside the dispatch write transaction: starts [job]'s scheduled run (a RUNNING execution), records it
     * as SKIPPED while a previous run is still in progress, or does nothing when another dispatcher has
     * already handled this due run.
     *
     * [job] is what `findDue` returned, possibly before another dispatcher (an overlapping tick, or a second
     * server on one database) claimed it. The [PlatformLocks.SCHEDULER_DISPATCH] lock, held until this
     * transaction ends, serialises the dispatchers; under it the job is re-read, and a run is started only
     * while the job is still enabled and its `next_run_at` is still the due value [job] carries. That
     * covers a dispatcher that gets the lock after the first one finished and advanced the job (nothing is
     * RUNNING any more), as well as one that gets it while the first run is still in progress (the RUNNING
     * row is then visible). The finish and the advance commit together (see [finishExecution]), so a
     * dispatcher never sees a finished run whose schedule has not moved on. On SQLite the write transaction
     * already serialises writers. A MANUAL "run now" ([runNow]) takes no lock and is not de-duplicated.
     */
    private fun claimScheduledRun(
        job: ScheduledJob,
        now: Instant,
    ): ScheduledRunClaim {
        writeLock.lock(PlatformLocks.SCHEDULER_DISPATCH)
        val current = jobRepo.findById(job.id)
        if (current == null || !current.enabled || current.nextRunAt != job.nextRunAt || current.nextRunAt > now) {
            return ScheduledRunClaim.AlreadyHandled
        }
        if (execRepo.hasRunningFor(job.id)) {
            execRepo.insertSkipped(job.id, TriggerSource.SCHEDULED, now, "previous run still in progress")
            return ScheduledRunClaim.Overlapping
        }
        return ScheduledRunClaim.Started(execRepo.insertRunning(job.id, TriggerSource.SCHEDULED, now))
    }

    /**
     * The restored paths awaiting review that [job]'s executor writes to. Empty — the job may run —
     * when there is none, or when the job has no executor (that failure is recorded as before).
     */
    private suspend fun blockedRestoredPaths(job: ScheduledJob): Set<RestoredPathSetting> {
        val written = executors.firstOrNull { it.type == job.type }?.restoredPathsWritten.orEmpty()
        if (written.isEmpty()) return emptySet()
        return written intersect pendingRestoredPaths()
    }

    /**
     * Records the paused run as SKIPPED and moves the schedule on. Nothing is lost by skipping: a
     * DATEV catch-up enumerates every period the export log lacks, so the first run after the
     * review exports the skipped periods too.
     */
    private suspend fun skipForRestoredPaths(
        job: ScheduledJob,
        blocked: Set<RestoredPathSetting>,
        now: Instant,
    ) {
        logger.warn(
            "job {} ({}) skipped: it writes to restored paths {} that belong to another installation " +
                "and await an administrator's review (/api/v1/backup/restored-paths)",
            job.id,
            job.type,
            blocked,
        )
        tx.run(write = true) {
            execRepo.insertSkipped(job.id, TriggerSource.SCHEDULED, now, "restored paths need review: $blocked")
        }
        advanceNextRun(job, JobStatus.SKIPPED)
    }

    private suspend fun runAndRecord(
        job: ScheduledJob,
        running: JobExecution,
        advanceSchedule: Boolean,
    ): JobExecution {
        val executor = executors.firstOrNull { it.type == job.type }
        if (executor == null) {
            return finishExecution(job, running, JobStatus.FAILED, null, "no executor registered for type ${job.type}", advanceSchedule)
        }

        val output: String =
            try {
                executor.execute(job.parametersJson)
            } catch (e: JobPartiallyFailedException) {
                logger.warn("job {} ({}) completed with failures: {}", job.id, job.type, e.message)
                return finishExecution(job, running, JobStatus.FAILED, e.resultMessage, e.message, advanceSchedule)
            } catch (e: PosException) {
                return finishExecution(job, running, JobStatus.FAILED, null, e.message ?: e.code.name, advanceSchedule)
            } catch (e: Throwable) {
                logger.error("executor threw for job ${job.id}", e)
                return finishExecution(job, running, JobStatus.FAILED, null, e.toString(), advanceSchedule)
            }

        val finalExec = finishExecution(job, running, JobStatus.SUCCESS, output, null, advanceSchedule)
        tx.run(write = true) { execRepo.pruneExceeding(job.id, executor.historyRetention) }
        return finalExec
    }

    private suspend fun finishExecution(
        job: ScheduledJob,
        running: JobExecution,
        status: JobStatus,
        resultMessage: String?,
        errorMessage: String?,
        advanceSchedule: Boolean,
    ): JobExecution {
        val finishedAt = clock()
        val next = if (advanceSchedule) nextRunOrNull(job) else null
        // One transaction: a dispatcher waiting on the dispatch lock must never see the run finished while
        // the schedule still shows it due, or it would start the same run again.
        try {
            tx.run(write = true) {
                execRepo.markFinished(running.id, finishedAt, status, resultMessage, errorMessage)
                if (next != null) {
                    jobRepo.updateScheduleState(job.id, next, clock(), status.name)
                } else {
                    // Manual run, or a schedule that cannot be computed: record the outcome so the job card
                    // agrees with the executions list.
                    jobRepo.recordLastRun(job.id, finishedAt, status.name)
                }
            }
        } catch (e: Exception) {
            // Never leave the run RUNNING: every later claim would see it in progress and skip the job
            // until a restart. Record the finish on its own; the schedule is retried on the next run.
            logger.error("could not record the finish and schedule of job ${job.id} together; recording the finish alone", e)
            tx.run(write = true) { execRepo.markFinished(running.id, finishedAt, status, resultMessage, errorMessage) }
        }
        return running.copy(finishedAt = finishedAt, status = status, resultMessage = resultMessage, errorMessage = errorMessage)
    }

    /** [nextRunOf], or null (logged) when the stored schedule is invalid, so the run's finish is still recorded. */
    private fun nextRunOrNull(job: ScheduledJob): Instant? =
        try {
            nextRunOf(job)
        } catch (e: IllegalArgumentException) {
            logger.error("job {} ({}) has an invalid schedule; next run not advanced", job.id, job.type, e)
            null
        }

    private suspend fun advanceNextRun(
        job: ScheduledJob,
        status: JobStatus,
    ) {
        val next = nextRunOf(job)
        tx.run(write = true) { jobRepo.updateScheduleState(job.id, next, clock(), status.name) }
    }

    private fun nextRunOf(job: ScheduledJob): Instant {
        val zone = runCatching { ZoneId.of(job.timezone) }.getOrDefault(ZoneId.of("Europe/Berlin"))
        return calculator.next(job.frequency, job.timeOfDay, job.dayOfWeek, job.dayOfMonth, zone, clock())
    }

    @TestOnlyApi
    suspend fun recoverOrphans() {
        val orphanCount = tx.run(write = true) { execRepo.markOrphanRunningAsFailed("interrupted by server restart") }
        if (orphanCount > 0) logger.warn("recovered $orphanCount orphan RUNNING executions")

        val now = clock()
        val missed = tx.run { jobRepo.findDue(now) }
        missed.forEach { job ->
            tx.run(write = true) {
                execRepo.insertSkipped(job.id, TriggerSource.SCHEDULED, now, "missed while server was down")
            }
            advanceNextRun(job, JobStatus.SKIPPED)
        }
        if (missed.isNotEmpty()) logger.info("marked ${missed.size} missed runs as SKIPPED on boot")
    }
}
