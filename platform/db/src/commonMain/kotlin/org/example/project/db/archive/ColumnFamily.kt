package org.example.project.db.archive

/** The logical type of an archived column, the same on both engines; it decides the column's canonical spelling. */
enum class ColumnFamily {
    TEXT,
    INTEGER,
    DECIMAL,
    BOOLEAN,
    TIMESTAMP,
    TIMESTAMPTZ,
    DATE,
    TIME,
    UUID,
    JSON,
    REAL,
    BINARY,
}
