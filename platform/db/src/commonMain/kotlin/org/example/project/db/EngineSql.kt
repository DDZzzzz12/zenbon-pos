package org.example.project.db

/** SQL that differs between engines. */
interface EngineSql {
    /** Call after inserting an explicit id so the next generated id does not collide with it. */
    fun resyncIdSequence(
        table: String,
        idColumn: String,
    )

    /**
     * The id the database generated for the last insert on this connection (SQLite `last_insert_rowid()`,
     * PostgreSQL `lastval()`): the engine-neutral way to read back a generated id, since shared SQL has no
     * `RETURNING`. Call it inside the inserting transaction, right after the insert, before any other
     * insert or sequence call.
     */
    fun lastInsertId(): Long
}
