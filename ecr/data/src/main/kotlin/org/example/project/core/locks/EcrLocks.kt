package org.example.project.core.locks

import org.example.project.db.LockKey

/**
 * Every [org.example.project.db.WriteLock] key the ecr area takes, allocated in one place so no two
 * features share an id by accident. The ecr range is [FIRST_ID]–[LAST_ID] (platform: 1000–1999, in
 * `PlatformLocks`; fiscal: 5000–5999, in `FiscalLocks`, which holds the Z-Bon / Kassenbuch lock). Add a new
 * key here, with the next free id, never inline in a feature.
 *
 * The keys here are advisory locks: [ORDER_NUMBER_SEED] (3000) and [BILL_NUMBER_SEED] (3001) serialise creating
 * a counter row that does not exist yet. An advisory key excludes only the writers that take it too, so every
 * other writer of what it guards must be listed in the key's KDoc together with the lock order it takes the key in.
 * A lock on an existing ecr row is not an advisory key: it is the value-neutral `UPDATE` of that row
 * (`RTableRepository.lockRow`, `TableSessionRepository.lockRow`), which excludes every writer of the row, fiscal
 * and accounting code included.
 */
object EcrLocks {
    const val FIRST_ID = 3000L
    const val LAST_ID = 3999L

    /**
     * Serialises creating the `order_number_sequence` row (`prefix = 'ORD'`) on an install that has none, so two
     * first orders do not both insert it and run into `order_number_sequence_prefix_unique`. Taken only by
     * `OrderNumberAllocator.ensureSeeded`, only while the row is missing, in its own READ COMMITTED write
     * transaction, which `OrderService.prepareSettings` opens before the order transaction (of `createOrder` and of
     * the table-session voucher sale) and with no other transaction open; it is never nested with another lock. The row's other
     * writers take no lock: an issuance (`OrderNumberAllocator.next`) increments the existing row under its row
     * lock, and the dev reset (`BootSeeds.resetTables`) drops and recreates the table.
     */
    val ORDER_NUMBER_SEED = LockKey(3000L, "order.number-sequence-seed")

    /**
     * Serialises creating a month's `bill_number_sequence` row (`period` = `yyMM`), so two first bills of a month do
     * not both insert it and run into `bill_number_sequence_period_unique`. Taken only by `BillNumberAllocator`, only
     * while the month's row is missing, at two sites:
     * - `BillNumberAllocator.ensureSeeded`, in its own READ COMMITTED write transaction opened with no other
     *   transaction open; there it is never nested with another lock;
     * - inline in `BillNumberAllocator.next`, on the bill's (or accounting's clearing bill's) transaction when the
     *   month's row is still missing there (a month boundary crossed after the seed, or a caller that does not seed
     *   first); there it comes last on the caller's transaction, after whatever locks it already holds (on
     *   `createBill`: `r_table`, then `table_session`; accounting's clearing bill holds no row lock but
     *   `AccountingLocks.ALLOCATION_LEDGER` (4004), the first statement of its transaction). The month row does not
     *   exist yet at that point: it is created, and then locked by its increment, under this lock. No ecr path takes
     *   an `AccountingLocks` key, so the order stays acyclic.
     *
     * The row's other writers take no lock: an issuance (`BillNumberAllocator.next`) increments the existing row
     * under its row lock, and the dev reset (`BootSeeds.resetTables`) drops and recreates the table.
     */
    val BILL_NUMBER_SEED = LockKey(3001L, "bill.number-sequence-seed")
}
