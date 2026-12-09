package org.example.project.database

/** What kind of object differs between a live schema and the baseline snapshot. */
enum class DriftKind(
    val label: String,
) {
    MISSING_TABLE("missing table"),
    EXTRA_TABLE("extra table"),
    MISSING_COLUMN("missing column"),
    EXTRA_COLUMN("extra column"),
    COLUMN_TYPE("column type"),
    COLUMN_NULLABILITY("column nullability"),
    COLUMN_DEFAULT("column default"),
    CONSTRAINT("constraint"),
    FOREIGN_KEY("foreign key"),
    INDEX("index"),
}
