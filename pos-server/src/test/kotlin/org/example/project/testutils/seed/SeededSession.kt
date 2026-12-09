package org.example.project.testutils.seed

/** A table and the open session [TestSeed.tableWithSession] put on it. */
data class SeededSession(
    val tableId: Long,
    val sessionId: Long,
)
