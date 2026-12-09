package org.example.project.features.tse

import org.example.project.features.tse.domain.models.NewTseTransaction
import org.example.project.features.tse.domain.models.TseTransactionRecord
import org.example.project.features.tse.domain.models.TseTransactionResult
import org.example.project.features.tse.domain.repository.TseTransactionRepository

/**
 * A repository whose inserts and/or result writes fail like a lost database connection.
 *
 * [failCreates]/[failUpdates] fail PERMANENTLY for the lifetime of this instance, because the signer repeats a
 * write that failed with an [java.sql.SQLException]: a fake that failed only once would be repeated straight into
 * success. A caller that must survive the failure uses a second, real repository — which is what a genuine retry
 * after an outage looks like. [failCreatesOnce]/[failUpdatesOnce] fail the first call only: the transient fault the
 * signer's repeat must absorb.
 */
class FailingWritesRepository(
    private val delegate: TseTransactionRepository,
    private val failCreates: Boolean = false,
    private val failUpdates: Boolean = false,
    private var failCreatesOnce: Boolean = false,
    private var failUpdatesOnce: Boolean = false,
) : TseTransactionRepository by delegate {
    var inserts = 0
        private set
    var results = 0
        private set

    override fun insert(new: NewTseTransaction): TseTransactionRecord {
        inserts++
        if (failCreates) throw java.sql.SQLException("connection lost")
        if (failCreatesOnce) {
            failCreatesOnce = false
            throw java.sql.SQLException("connection lost once")
        }
        return delegate.insert(new)
    }

    override fun recordResult(
        id: Long,
        result: TseTransactionResult,
    ): TseTransactionRecord? {
        results++
        if (failUpdates) throw java.sql.SQLException("connection lost")
        if (failUpdatesOnce) {
            failUpdatesOnce = false
            throw java.sql.SQLException("connection lost once")
        }
        return delegate.recordResult(id, result)
    }
}
