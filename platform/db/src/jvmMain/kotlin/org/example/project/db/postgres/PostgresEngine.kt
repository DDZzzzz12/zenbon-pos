package org.example.project.db.postgres

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.asJdbcDriver
import org.example.project.db.DatabaseEngine
import org.example.project.db.DbErrors
import org.example.project.db.EngineKind
import org.example.project.db.EngineSql
import org.example.project.db.Transactor
import org.example.project.db.WriteLock
import javax.sql.DataSource

/**
 * The PostgreSQL [DatabaseEngine] over [dataSource]. Fails fast unless the data source carries
 * `stringtype=unspecified`: SQLDelight binds decimals, instants and dates as text, which the server
 * must type itself rather than receive as varchar.
 */
class PostgresEngine(
    dataSource: DataSource,
) : DatabaseEngine {
    override val kind: EngineKind = EngineKind.POSTGRES

    // Every connection the driver opens goes through the pin, so a session lock's transactions run on its connection.
    private val pinning = ConnectionPinningDataSource(dataSource)
    override val driver: SqlDriver = pinning.asJdbcDriver()
    override val transactor: Transactor
    override val writeLock: WriteLock
    override val errors: DbErrors = PostgresErrors
    override val sql: EngineSql

    init {
        try {
            requireStringTypeUnspecified(driver)
        } catch (e: Exception) {
            driver.close()
            throw e
        }
        transactor = PostgresTransactor(driver)
        writeLock = PostgresWriteLock(driver, PostgresSessionLock(pinning))
        sql = PostgresEngineSql(driver)
    }

    override fun close() = driver.close()

    private fun requireStringTypeUnspecified(driver: SqlDriver) {
        try {
            driver.executeQuery(null, "SELECT ? + 0.5", { QueryResult.Unit }, 1) { bindString(0, "1.5") }.value
        } catch (e: Exception) {
            if (!isOperatorMissing(e)) throw e
            throw IllegalArgumentException(
                "The DataSource must use stringtype=unspecified (PGSimpleDataSource.stringType = \"unspecified\", " +
                    "or ?stringtype=unspecified in the JDBC URL); text parameters would otherwise be sent as varchar.",
                e,
            )
        }
    }

    /** SQLState 42883 (undefined function/operator): varchar + numeric has no operator. */
    private fun isOperatorMissing(error: Throwable): Boolean =
        generateSequence(error) { it.cause?.takeIf { cause -> cause !== it } }
            .take(16)
            .any { it is java.sql.SQLException && it.sqlState == "42883" }
}
