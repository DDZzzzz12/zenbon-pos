package org.example.project.core.locks

import org.example.project.db.LockKey

/**
 * Every [org.example.project.db.WriteLock] key the accounting area takes, allocated in one place so no
 * two features share an id by accident. The accounting range is 4000–4999; 1000–1999 belongs to the
 * platform, 2000–2999 to the backoffice, 3000–3999 to the ecr area and 5000–5999 to the fiscal area
 * (`FiscalLocks`, which holds the Z-Bon / Kassenbuch lock), all outside this object. Add a new key here, with the next free id, never inline in a feature.
 */
object AccountingLocks {
    /**
     * Serialises creating the singleton `issue_report_settings` row on a fresh install, so two first
     * requests do not both insert it and run into the primary key. Taken only while the row is missing.
     */
    val ISSUE_REPORT_SETTINGS_ROW = LockKey(4001L, "issuereport.settings.row")

    /**
     * Serialises bank-statement ingest: `ParsedStatementWriter` takes it as the first statement of its write
     * transaction, so `StatementDuplicateMarker`'s candidate read and its overlap/duplicate marks for one
     * import never interleave with another's. Without it, two overlapping imports of one account running at
     * the same time each miss the other's uncommitted entries and neither marks the repeats, and there is no
     * unique key to fall back on (two genuine same-day payments look alike), so a payment would reach the
     * allocation queue twice. Global rather than per account: the overlap key (IBAN or account number) is not
     * a lock id, and imports are rare. On SQLite it is a no-op (`BEGIN IMMEDIATE` already serialises writers).
     * No other lock is held with it.
     */
    val STATEMENT_INGEST = LockKey(4002L, "bankstatement.ingest")

    /**
     * Serialises seeding a year's `ar_number_sequence` row. `ArNumberSequenceRepositoryImpl.nextNumber` increments
     * first, so a year that already has its row never takes this lock: the increment's `UPDATE` row lock serialises
     * those issuances. Only when the increment finds no row is this taken, on the issuing write transaction; the
     * increment is then tried again (under READ COMMITTED it sees a concurrent seeder's committed row) and the row is
     * inserted only on a second miss. Seeding inside the issuing transaction is what lets a rolled-back first issuance
     * leave no row behind, keeping the §14 UStG sequence gapless.
     *
     * Lock order on the issuing transaction: whatever the caller already holds ([ALLOCATION_LEDGER] comes before this
     * key whenever a transaction holds both), then the counter row (the increment; on a seed it locks nothing, the
     * row being missing), then this key, under which the inserted row is created. No ecr key is held with it, and
     * nothing is taken after it. On SQLite it is a no-op (`BEGIN IMMEDIATE` already
     * serialises writers). Were two first issuances ever to both insert, the loser would fail on
     * `ar_number_sequence_prefix_year_unique`, which the service maps to 409 `SALES_INVOICE_NUMBER_COLLISION`.
     */
    val AR_NUMBER_SEED = LockKey(4003L, "salesinvoice.ar-number-seed")

    /**
     * Serialises the allocation ledger: every `payment_allocation` write and every read of a residual or of a
     * target's status that such a write depends on. Taken as the **first statement** of each write transaction that
     * allocates, reverses or cancels — `AllocationServiceImpl.create`/`createAll`/`reverse`, the AP cancellation
     * (`InvoiceCancellationServiceImpl`), the AR cancellation and the till settlement's first transaction
     * (`SalesInvoiceServiceImpl.cancel`/`settleAtTill`) and the reversal sweep (`ReversalJobExecutor`, the sweep's one
     * lock owner) —
     * and again by `AllocationWriter.allocate`/`remove` themselves, so a caller that forgets cannot lose an update
     * (`pg_advisory_xact_lock` is re-entrant within a transaction).
     *
     * Why: the residual recompute and the headroom/status checks are read-modify-writes. Under READ COMMITTED two
     * allocations on one target each recompute from their own view and the later commit wins (a lost update), two
     * settlements of one receivable both pass `amount <= open_amount`, and an allocation and a cancellation both pass
     * their status checks. One global key rather than per-row keys: an allocation touches up to three rows (source,
     * target, counter leg) and a cancellation two invoices, so per-row keys would need a lock order of their own;
     * allocation writes are rare back-office actions.
     *
     * Lock order: this key first, then [STATEMENT_INGEST] (a path needing both takes this one first and never the
     * other way round), then the AR number row (the increment), then [AR_NUMBER_SEED], then ecr's keys as the clearing
     * bill takes them (the `bill_number_sequence` month row, and `EcrLocks.BILL_NUMBER_SEED` only on a missing month).
     * No ecr path takes any accounting key, so the order has no cycle. On SQLite it is a no-op (`BEGIN IMMEDIATE`
     * already serialises writers).
     */
    val ALLOCATION_LEDGER = LockKey(4004L, "allocation.ledger")
}
