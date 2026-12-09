package org.example.project.db.sqlite

import app.cash.sqldelight.TransacterImpl
import app.cash.sqldelight.db.SqlDriver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import org.example.project.db.Isolation
import org.example.project.db.Transactor

/**
 * SQLite [Transactor]. The block runs on one IO thread in a SQLDelight transaction, whose connection
 * the driver pins to that thread, so the store's queries all join it. [run] with `write = true`
 * opens it as `BEGIN IMMEDIATE` ([lockForWriting]): writers queue on the connection's busy timeout
 * and each sees the previous writer's commit. Reads stay deferred and, under WAL, never block.
 * The `isolation` argument is ignored: SQLite writes are fully serialised.
 */
class SqliteTransactor(
    private val driver: SqlDriver,
) : Transactor {
    private val transacter = object : TransacterImpl(driver) {}

    override suspend fun <T> run(
        write: Boolean,
        isolation: Isolation,
        block: () -> T,
    ): T = withContext(Dispatchers.IO) { runOnCurrentThread(write, block) }

    override suspend fun <T> runIndependent(block: () -> T): T {
        check(driver.currentTransaction() == null) { "runIndependent called inside an open SQLite transaction" }
        return run(write = true, block = block)
    }

    override fun isInTransaction(): Boolean = driver.currentTransaction() != null

    /** [run] without the thread switch; the transaction joins any already open on this thread. */
    internal fun <T> runOnCurrentThread(
        write: Boolean,
        block: () -> T,
    ): T {
        val nested = driver.currentTransaction() != null
        return transacter.transactionWithResult {
            if (write) driver.lockForWriting(nested)
            block()
        }
    }
}
