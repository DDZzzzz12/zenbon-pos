package org.example.project.database

/** One difference: the kind, the object it is about (`table`, `table.column`, `table.constraint`, index name) and what is wrong. */
data class SchemaDifference(
    val kind: DriftKind,
    val subject: String,
    val detail: String,
) {
    /** The stable one-line text: `<kind>: <subject> (<detail>)`. */
    fun text(): String = "${kind.label}: $subject ($detail)"
}
