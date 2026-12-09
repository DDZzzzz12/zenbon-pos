package org.example.project.db

/**
 * Engine-neutral classification of a database failure.
 *
 * [SERIALIZATION_FAILURE]: the database aborted the transaction for a serialization failure or a deadlock
 * (PostgreSQL 40001/40P01); nothing was committed and re-running the whole transaction is safe.
 * [BUSY]: the database could not take a lock in time (PostgreSQL 55P03 lock not available, SQLite `SQLITE_BUSY`).
 */
enum class DbErrorKind { UNIQUE_VIOLATION, FOREIGN_KEY_VIOLATION, SERIALIZATION_FAILURE, BUSY, OTHER }
