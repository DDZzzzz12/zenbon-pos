package org.example.project.core.locks

import org.example.project.db.LockKey

/**
 * Every [org.example.project.db.WriteLock] key the fiscal area takes, allocated in one place so no two
 * features share an id by accident. The fiscal range is [FIRST_ID]–[LAST_ID] (platform: 1000–1999 in
 * `PlatformLocks`, backoffice: 2000–2999, ecr: 3000–3999 in `EcrLocks`, accounting: 4000–4999 in
 * `AccountingLocks`). Add a new key here, with the next free id, never inline in a feature.
 *
 * The raw advisory id 1 the Z-Bon and Kassenbuch writers used to take as SQL text is retired: it is
 * [CASH_LEDGER] now. No code may take id 1 again; `NoRawAdvisoryLockLiteralTest` fails the build
 * on an advisory lock written as SQL text outside `:platform-db`.
 */
object FiscalLocks {
    const val FIRST_ID = 5000L
    const val LAST_ID = 5999L

    /**
     * Serialises every write to the fiscal cash ledger (Kassenbuch entries, cash-book transfers and closes, tip
     * payouts and settlements) against each other and against the Z-Bon closing. The closing runs under
     * REPEATABLE_READ; a Kassenbuch entry committed inside its snapshot would be invisible to it and stranded
     * `is_locked = false`. The lock also makes the Kassenminus guard's balance read and the booking it allows one
     * step, so two withdrawals cannot both pass against the same cash.
     *
     * Taken by:
     * - `KassenbuchServiceImpl.createSignedEntry` (entries, corrections, cash counts, cash tip payouts and their
     *   reversals);
     * - the BANK_PAYROLL tip settlement (`KassenbuchServiceImpl.settleEmployeeTipViaBankPayroll`) and its reversal
     *   (`KassenbuchServiceImpl.reverseEmployeeTipSettlement`);
     * - `CashBookTransferServiceImpl.createTransfer` and `reverseTransfer`;
     * - `CashBookCloseServiceImpl.close`;
     * - `ZBonServiceImpl.createReport`, at session level (`WriteLock.withSessionLock`) before its REPEATABLE_READ
     *   transaction begins, and again (granted at once) as that transaction's first statement.
     *
     * Writers that take no lock of their own and rely on their caller holding this one: `InClosingEntryWriter`,
     * `EmployeeTipPayoutBooking`, `EmployeeTipSettlementReversal`, `ClosingTopUp`, `ClosingTipPayoutBooker`,
     * `ClosingCashCountBooker`, `KassenminusGuard` and `KassenbuchBookingHook`.
     *
     * Lock order: taken as the first statement of its transaction (and re-taken on each `withRetryThrows`
     * attempt, since a rollback releases it), never together with an `EcrLocks` or `AccountingLocks` key. Row
     * locks taken under it (the Z-Bon's `r_table` and `table_session` locks) come after it.
     *
     * The Z-Bon closing is the exception: on PostgreSQL a REPEATABLE_READ snapshot is fixed when the transaction's
     * first statement starts, so a lock taken as that statement is granted only after the snapshot, and a writer
     * that held it and committed in the meantime would be invisible to the closing. The closing therefore takes the
     * key at session level on its own connection before its transaction begins and holds it across every retry
     * attempt; the session and the transaction form of the key conflict with each other.
     *
     * The move from id 1 to 5000 needs no migration: the lock keeps no state (the session form ends with its
     * connection at the latest), and only this server process takes it (one server per database; an update stops
     * the old process first).
     */
    val CASH_LEDGER = LockKey(5000L, "fiscal.cash-ledger")
}
