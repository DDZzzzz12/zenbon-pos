package org.example.project.db

/** Identifies an application-level lock: a numeric [id] for the engine and a [name] for diagnostics. */
data class LockKey(
    val id: Long,
    val name: String,
)
