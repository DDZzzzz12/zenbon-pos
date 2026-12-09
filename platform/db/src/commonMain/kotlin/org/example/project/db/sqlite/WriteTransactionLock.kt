package org.example.project.db.sqlite

import app.cash.sqldelight.db.SqlDriver

/**
 * Takes SQLite's write lock for the transaction this thread has just opened on [this] driver, so the
 * transaction behaves as `BEGIN IMMEDIATE`. Must be the first statement of the transaction;
 * [nested] says whether another transaction was already open on this thread when it was opened.
 *
 * Why: a deferred transaction that reads and then writes cannot wait for the lock under WAL — if
 * another writer committed after its read it fails at once with `SQLITE_BUSY_SNAPSHOT`, which the
 * busy timeout does not retry. Taking the lock up front makes concurrent writers queue on the busy
 * timeout instead and see each other's commits (a check-then-insert stays race-free).
 */
internal expect fun SqlDriver.lockForWriting(nested: Boolean)
