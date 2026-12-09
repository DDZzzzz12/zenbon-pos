package org.example.project.features.tse.domain.repository

import org.example.project.features.tse.domain.models.TseTransactionRecord

/**
 * The read port ecr and accounting reach `tse_transaction` through: fiscal owns the table, and `:ecr-data` cannot
 * depend on `:fiscal-data`. Implemented in `:fiscal-server`, bound in the host's DI. Never opens a transaction:
 * every call runs on the caller's.
 */
interface TseTransactionReader {
    /** The row with [id], or null when there is none. */
    fun findById(id: Long): TseTransactionRecord?

    /** The rows among [ids] that exist, keyed by id; an id with no row is absent. */
    fun findByIds(ids: Collection<Long>): Map<Long, TseTransactionRecord>
}
