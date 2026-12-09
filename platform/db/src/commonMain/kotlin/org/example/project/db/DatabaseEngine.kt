package org.example.project.db

import app.cash.sqldelight.db.SqlDriver

/** One open database and the engine-specific services around it. */
interface DatabaseEngine : AutoCloseable {
    val kind: EngineKind
    val driver: SqlDriver
    val transactor: Transactor
    val writeLock: WriteLock
    val errors: DbErrors
    val sql: EngineSql
}
