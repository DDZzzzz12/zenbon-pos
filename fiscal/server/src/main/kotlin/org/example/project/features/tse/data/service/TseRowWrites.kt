package org.example.project.features.tse.data.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.example.project.db.Transactor
import org.example.project.infrastructure.errors.PosException
import org.slf4j.LoggerFactory
import java.sql.SQLException

/**
 * The write of a `tse_transaction` row that records a device answer: the device has already started, finished or
 * signed, so neither a cancelled caller nor one transient database fault may lose the row. `TseSetupTerminal`'s
 * terminal-flag writes after commissioning and a factory reset use it for the same reason.
 *
 * [write] runs each attempt in its own `tx.run(write = true)` under [NonCancellable], up to [ATTEMPTS] times, and
 * repeats only a failure that is (or is caused by) an [SQLException]: a dropped pooled connection, a serialisation
 * abort, a lock timeout. That is the resilience the former Exposed transaction retry gave these writes; a
 * `Transactor` runs a block once on every engine. The device is never called again; only the database write
 * is repeated. A [PosException], a [CancellationException] and any other failure (a row that vanished) are rethrown at
 * once. The block receives whether this is a repeat, so a write whose earlier commit may have succeeded with its
 * acknowledgement lost can look for its own row first instead of writing it twice.
 */
internal object TseRowWrites {
    const val ATTEMPTS = 3

    private val logger = LoggerFactory.getLogger(TseRowWrites::class.java)

    suspend fun <T> write(
        tx: Transactor,
        block: (isRetry: Boolean) -> T,
    ): T = withContext(NonCancellable) { attempt(tx, block, number = 1) }

    private suspend fun <T> attempt(
        tx: Transactor,
        block: (isRetry: Boolean) -> T,
        number: Int,
    ): T =
        try {
            tx.run(write = true) { block(number > 1) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: PosException) {
            throw e
        } catch (e: Exception) {
            if (number >= ATTEMPTS || !e.isCausedBySqlException()) throw e
            logger.warn("TSE row write failed (attempt $number of $ATTEMPTS), repeating the database write only: ${e.message}")
            attempt(tx, block, number + 1)
        }

    private fun Throwable.isCausedBySqlException(): Boolean = generateSequence(this) { it.cause }.take(16).any { it is SQLException }
}
