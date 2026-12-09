package org.example.project.db

/** Maps engine-specific exceptions to engine-neutral answers. Both functions walk the cause chain. */
interface DbErrors {
    fun kindOf(error: Throwable): DbErrorKind

    fun violates(
        error: Throwable,
        key: UniqueKey,
    ): Boolean
}
