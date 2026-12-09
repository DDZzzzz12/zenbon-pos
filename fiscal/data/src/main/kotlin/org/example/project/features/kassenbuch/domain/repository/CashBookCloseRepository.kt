package org.example.project.features.kassenbuch.domain.repository

import org.example.project.features.kassenbuch.domain.models.CashBookCloseRecord
import org.example.project.features.kassenbuch.domain.models.NewCashBookClose

/**
 * Kassenstürze of non-fiscal cash books (`cash_book_close`) as records. Every member is non-suspend and runs on the
 * caller's transaction.
 */
interface CashBookCloseRepository {
    /** The latest close of book [cashBookId] (latest `period_end`, then highest id), or null when it was never closed. */
    fun latestFor(cashBookId: Long): CashBookCloseRecord?

    /** Every close of book [cashBookId], latest `period_end` first, then id descending. */
    fun historyOf(cashBookId: Long): List<CashBookCloseRecord>

    /** Inserts [close] and returns it as stored, amounts at scale 4. */
    fun create(close: NewCashBookClose): CashBookCloseRecord
}
