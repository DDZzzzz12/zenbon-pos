package org.example.project.db.postgres

import app.cash.sqldelight.TransacterImpl
import app.cash.sqldelight.db.SqlDriver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import org.example.project.db.Isolation
import org.example.project.db.Transactor

/**
 * PostgreSQL [Transactor]. The block runs blocking on one IO thread in a SQLDelight transaction whose
 * connection the driver pins to that thread. A non-default [Isolation] is set as the first statement.
 * [write] needs no special handling: Postgres does not serialise writers.
 */
class PostgresTransactor(
    private val driver: SqlDriver,
) : Transactor {
    private val transacter = object : TransacterImpl(driver) {}

    override suspend fun <T> run(
        write: Boolean,
        isolation: Isolation,
        block: () -> T,
    ): T =
        withContext(Dispatchers.IO) {
            transacter.transactionWithResult {
                if (isolation != Isolation.READ_COMMITTED) {
                    driver.execute(null, "SET TRANSACTION ISOLATION LEVEL ${levelSql(isolation)}", 0)
                }
                block()
            }
        }

    override suspend fun <T> runIndependent(block: () -> T): T = run(write = true, block = block)

    override fun isInTransaction(): Boolean = driver.currentTransaction() != null

    private fun levelSql(isolation: Isolation): String =
        when (isolation) {
            Isolation.READ_COMMITTED -> "READ COMMITTED"
            Isolation.REPEATABLE_READ -> "REPEATABLE READ"
            Isolation.SERIALIZABLE -> "SERIALIZABLE"
        }
}
