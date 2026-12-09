package org.example.project.features.employee.data.repository

/**
 * A value to write to a column an update may clear: [value] may be null, which clears it. A null
 * `ColumnWrite` (rather than one holding null) means "keep the column as stored at write time".
 */
internal class ColumnWrite<T>(
    val value: T,
)

/**
 * The value to write when the request [sent] this field and it differs from [current] (the row as the
 * repository read it); null means "keep the column as stored". Writing only changed columns is what keeps
 * a concurrent edit to another column from being reverted.
 */
internal fun <T> T.changedFrom(
    sent: Boolean,
    current: T,
): ColumnWrite<T>? = if (sent && this != current) ColumnWrite(this) else null
