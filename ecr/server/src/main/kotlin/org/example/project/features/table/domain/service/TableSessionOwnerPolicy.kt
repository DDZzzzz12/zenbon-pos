package org.example.project.features.table.domain.service

import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.table.domain.models.RTableRecord

/**
 * Decides who owns a NEW table session. Never consulted while the table has an active session — an
 * active session is always reused and its owner never changes.
 *
 * Both methods are non-suspend and run on the caller's transaction, after the caller has locked the table
 * row, and may run `RotationAssignmentService.pickInTransaction`, so a retried transaction decides afresh and
 * a rolled-back one rolls the pick back with it. `roundRobin` is the shop's round-robin setting, read by the
 * caller before its transaction opens.
 *
 * For a terminal-role acting employee (an order station) both methods apply one rule, first match
 * wins: a takeaway or virtual table → 409 STATION_TABLE_VIRTUAL; an owner named by the caller → 409
 * STATION_TABLE_REQUIRES_ROTATION; round-robin on → the rotation pick (empty pool → 409
 * ROTATION_POOL_EMPTY); round-robin off → 409 STATION_TABLE_REQUIRES_ROTATION.
 *
 * Spec: docs/superpowers/specs/2026-09-14-station-table-session-ownership-design.md §3, §4.1.
 */
interface TableSessionOwnerPolicy {
    /**
     * The owner of a table's opening: the first order on a free table (`POST /api/orders` with `tableId`)
     * and the legacy `GET /api/tables/{id}/currentSession` of a paired terminal. A person resolves as it
     * always has: [OwnerRequest.forEmployeeNumber], else the rotation pick when [roundRobin] is on and the
     * table is neither takeaway nor virtual, else [OwnerRequest.acting]. A named owner that is a terminal-role
     * employee is refused with 400 VALIDATION_FAILED — a terminal account can never own a table session; an
     * unknown one with 404 EMPLOYEE_NOT_FOUND.
     *
     * Also reports whether the rotation pick ran ([OwnerDecision.rotated]) and whether it handed the table to
     * someone other than [OwnerRequest.expectedNextEmployeeId] ([OwnerDecision.rotationShifted]). A mismatch
     * never refuses the open.
     */
    fun ownerDecisionForNewSession(
        table: RTableRecord,
        request: OwnerRequest,
        roundRobin: Boolean,
    ): OwnerDecision

    /**
     * Owner of a session opened as a side effect of an item transfer. A person always owns it themselves:
     * rotation for persons on this path is out of scope (spec §8). A station's open is always rotated and
     * never shifted; a person's is never rotated.
     */
    fun ownerDecisionForBookingOpen(
        table: RTableRecord,
        acting: EmployeeRecord,
        roundRobin: Boolean,
    ): OwnerDecision
}
