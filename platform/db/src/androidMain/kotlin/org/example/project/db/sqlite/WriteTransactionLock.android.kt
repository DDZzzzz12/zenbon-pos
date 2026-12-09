package org.example.project.db.sqlite

import app.cash.sqldelight.db.SqlDriver

/**
 * Nothing to do: AndroidSqliteDriver opens every outermost transaction with
 * `beginTransactionNonExclusive()`, which is `BEGIN IMMEDIATE`, and a [nested] one joins it
 * (no raw COMMIT is issued here, so nesting cannot leak the outer work).
 */
internal actual fun SqlDriver.lockForWriting(nested: Boolean) = Unit
