package org.example.project.db.sqlite

import app.cash.sqldelight.db.SqlDriver
import org.example.project.db.DatabaseEngine
import org.example.project.db.DbErrors
import org.example.project.db.EngineKind
import org.example.project.db.EngineSql
import org.example.project.db.Transactor
import org.example.project.db.WriteLock

/** The SQLite [DatabaseEngine] over an already opened [driver]; [close] closes it. */
class SqliteEngine(
    override val driver: SqlDriver,
) : DatabaseEngine {
    override val kind: EngineKind = EngineKind.SQLITE
    override val transactor: Transactor = SqliteTransactor(driver)
    override val writeLock: WriteLock = SqliteWriteLock()
    override val errors: DbErrors = SqliteErrors()
    override val sql: EngineSql = SqliteEngineSql(driver)

    override fun close() = driver.close()
}
