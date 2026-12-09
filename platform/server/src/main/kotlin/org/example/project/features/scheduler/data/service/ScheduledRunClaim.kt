package org.example.project.features.scheduler.data.service

import org.example.project.features.scheduler.domain.models.JobExecution

/** What the scheduled dispatch of a due job decided under the dispatch lock (see `SchedulerEngine`). */
internal sealed interface ScheduledRunClaim {
    /** The run was started: [execution] is its RUNNING row. */
    data class Started(
        val execution: JobExecution,
    ) : ScheduledRunClaim

    /** A previous run is still in progress; the overlap was recorded as SKIPPED. */
    data object Overlapping : ScheduledRunClaim

    /**
     * Another dispatcher already handled this due run (its `next_run_at` moved on), or the job was
     * disabled, deleted or rescheduled meanwhile: nothing was recorded and nothing is to be done.
     */
    data object AlreadyHandled : ScheduledRunClaim
}
