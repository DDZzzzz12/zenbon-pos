package org.example.project.testutils.seed.zbon

import app.cash.sqldelight.db.QueryResult
import kotlinx.coroutines.runBlocking
import org.example.project.db.DatabaseEngine
import org.example.project.testutils.seed.TestDbScope

/**
 * Runs [block] in one write transaction of the scope's engine that is always rolled back, and returns what [block]
 * returned (step 5 S4m; the H2 tests' `transaction { try { … } finally { rollback() } }`). Inside [block] the
 * production repositories join the transaction and [inTransactionStrings] reads its uncommitted rows; `TestSql` and
 * `TestSeed` would not (they take a connection of their own).
 */
fun <T> TestDbScope.rolledBack(block: () -> T): T {
    var result: Result<T>? = null
    try {
        runBlocking {
            engine.transactor.run(write = true) {
                result = runCatching(block)
                throw RollbackSignal()
            }
        }
    } catch (_: RollbackSignal) {
        // the rollback this helper exists for
    }
    return checkNotNull(result) { "the rolled-back block never ran" }.getOrThrow()
}

/** The first column of every row [sql] answers, as text, read on the engine's driver (inside its open transaction). */
fun DatabaseEngine.inTransactionStrings(sql: String): List<String?> =
    driver
        .executeQuery(
            null,
            sql,
            { cursor ->
                val out = mutableListOf<String?>()
                while (cursor.next().value) out += cursor.getString(0)
                QueryResult.Value(out)
            },
            0,
        ).value

/** Thrown to end [rolledBack]'s transaction with a rollback. */
private class RollbackSignal : RuntimeException("rolled back on purpose")
