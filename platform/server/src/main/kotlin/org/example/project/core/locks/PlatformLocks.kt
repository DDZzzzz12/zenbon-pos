package org.example.project.core.locks

import org.example.project.db.LockKey

/**
 * Every [org.example.project.db.WriteLock] key the platform takes, allocated in one place so no two
 * features share an id by accident. The platform range is 1000–1999 (the fiscal range, 5000–5999, is in
 * `FiscalLocks`, which holds the Z-Bon / Kassenbuch lock). Add a new key here, with the next free id, never
 * inline in a feature.
 */
object PlatformLocks {
    /**
     * Serialises the scheduled dispatch of a due job: re-reading the job, the "is a run still in
     * progress?" check and the insert of the new RUNNING execution, so overlapping ticks (or two servers
     * on one database) cannot both start the same scheduled run. A MANUAL "run now" takes no lock.
     */
    val SCHEDULER_DISPATCH = LockKey(1001L, "scheduler.dispatch")

    /**
     * Serialises creating the singleton `update_settings` row on a fresh install, so two first requests
     * do not both insert it and run into the primary key. Taken only while the row is missing.
     */
    val UPDATE_SETTINGS_ROW = LockKey(1002L, "update.settings.row")

    /**
     * Serialises the read-modify-write of the round-robin order rotation cursor
     * (`shop_configuration` key `order_rotation_cursor`), which used to rely on a row `FOR UPDATE`.
     * An advisory lock blocks only those who take it, so both the read and the write take it.
     */
    val ORDER_ROTATION_CURSOR = LockKey(1003L, "setup.order-rotation-cursor")

    /**
     * Serialises inserting a missing `shop_configuration` row (`setSetting` upsert, `initializeDefaults`),
     * so two writers do not both insert the same (shop, key) and run into the primary key. Taken only
     * while the row is missing; never held while taking [ORDER_ROTATION_CURSOR].
     */
    val CONFIG_ROW_INSERT = LockKey(1004L, "setup.config-row-insert")

    // slice D: terminal

    /**
     * Serialises terminal-id allocation (the next free `TER-001`, `TER-002`, ...) in `TerminalRepository.create`
     * and `createUnbound`, so two concurrent registrations cannot compute the same id and run into the
     * unique `terminal_id` index.
     */
    val TERMINAL_CLIENT_ID = LockKey(1005L, "terminal.client-id-allocation")

    // slice E: employee

    /**
     * Serialises creating an employee: the username check, the next employee number for the role's
     * prefix (`getNextEmployeeNumber` reads the highest one) and the insert. Without it two concurrent
     * creates of one role read the same highest number and the second fails on the unique constraint.
     * Taken first in the write transaction of `EmployeeServiceImpl.createEmployee` and of the owner setup.
     * Ids 1005–1009 belong to slice D (terminals); 1011–1019 stay free for further employee locks.
     */
    val EMPLOYEE_CREATE = LockKey(1010L, "employee.create")
}
