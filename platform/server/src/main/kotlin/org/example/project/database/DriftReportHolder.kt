package org.example.project.database

/**
 * The latest [DriftReport] of this process, for `/health`. Empty until [SchemaDriftCheck.run] has run (a fresh install
 * does not run it: its schema is the baseline by construction).
 */
object DriftReportHolder {
    @Volatile
    private var latest: DriftReport? = null

    /** The report of the last check, or null when none ran in this process. */
    fun current(): DriftReport? = latest

    /** Stores [report] as the latest. */
    fun set(report: DriftReport) {
        latest = report
    }

    /** Forgets the stored report (tests, and an in-process re-boot). */
    fun clear() {
        latest = null
    }
}
