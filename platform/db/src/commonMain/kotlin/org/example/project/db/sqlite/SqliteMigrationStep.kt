package org.example.project.db.sqlite

/** One SQLite upgrade step: the [statements] that take a file from schema version `version - 1` to [version]. An empty list is a no-op step. */
class SqliteMigrationStep(
    val version: Int,
    val description: String,
    val statements: List<String>,
)
