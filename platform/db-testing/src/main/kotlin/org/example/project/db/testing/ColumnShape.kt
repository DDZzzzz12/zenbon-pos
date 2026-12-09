package org.example.project.db.testing

/**
 * [family] is one of text | integer | decimal | float | boolean | timestamp | timestamptz | binary | uuid | json | date.
 * `float` is a binary floating-point column: SQLite `REAL`, Postgres `real` or `double precision`.
 * [declaredType] is the SQLite declared type as written (`TEXT`, `INTEGER`, ...); null for Postgres, whose
 * type the family already names.
 */
data class ColumnShape(
    val name: String,
    val family: String,
    val nullable: Boolean,
    val default: String?,
    val declaredType: String? = null,
)
