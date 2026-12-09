package org.example.project.db

/** A unique constraint, named by [table], [columns] and the engine-visible [constraint] name. */
data class UniqueKey(
    val table: String,
    val columns: List<String>,
    val constraint: String,
)
