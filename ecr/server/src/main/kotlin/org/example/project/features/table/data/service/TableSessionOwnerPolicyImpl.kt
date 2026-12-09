package org.example.project.features.table.data.service

import io.ktor.http.HttpStatusCode
import org.example.project.core.domain.enums.employee.isTerminal
import org.example.project.core.error.PosErrorCode
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.order.domain.service.RotationAssignmentService
import org.example.project.features.table.domain.models.RTableRecord
import org.example.project.features.table.domain.service.OwnerDecision
import org.example.project.features.table.domain.service.OwnerRequest
import org.example.project.features.table.domain.service.TableSessionOwnerPolicy
import org.example.project.infrastructure.errors.PosException

class TableSessionOwnerPolicyImpl(
    private val employees: EmployeeRepository,
    private val rotationAssignmentService: RotationAssignmentService,
) : TableSessionOwnerPolicy {
    override fun ownerDecisionForNewSession(
        table: RTableRecord,
        request: OwnerRequest,
        roundRobin: Boolean,
    ): OwnerDecision {
        // A station that gets past stationOwner's refusals is always owned by the rotation pick. A station
        // ignores the till's expectation (spec §3.5): it never reports a shift.
        if (request.acting.role.isTerminal()) {
            return rotatedTo(stationOwner(table, request.forEmployeeNumber, roundRobin), expectedNextEmployeeId = null)
        }
        val named = request.forEmployeeNumber
        return when {
            named != null -> notRotated(resolveNamedOwner(named))
            // Takeaway (e.g. the seeded "Abholung") and virtual (e.g. voucher) tables never draw from
            // the waiter rotation — they fall through to the acting employee. A takeaway location is
            // not virtual, so testing isVirtual alone let every pickup order burn a waiter's turn (T9-18).
            roundRobin && !table.isTakeaway && !table.isVirtual ->
                rotatedTo(rotationAssignmentService.pickInTransaction(), request.expectedNextEmployeeId)
            else -> notRotated(request.acting)
        }
    }

    private fun notRotated(owner: EmployeeRecord) = OwnerDecision(owner, rotated = false, rotationShifted = false)

    /** Shifted only when the caller said whom it expected and the pick gave the table to someone else. */
    private fun rotatedTo(
        picked: EmployeeRecord,
        expectedNextEmployeeId: String?,
    ) = OwnerDecision(
        employee = picked,
        rotated = true,
        rotationShifted =
            expectedNextEmployeeId != null &&
                !picked.id
                    .toString()
                    .equals(expectedNextEmployeeId, ignoreCase = true),
    )

    /**
     * A named owner can never be a terminal account — that account is not a real person, and later
     * session creation refuses it with an `IllegalStateException` (500) if it slips through here.
     */
    private fun resolveNamedOwner(forEmployeeNumber: String): EmployeeRecord {
        val requested = employees.getEmployeeByEmployeeNumber(forEmployeeNumber) ?: throw employeeNotFound(forEmployeeNumber)
        if (requested.role.isTerminal()) throw terminalCannotOwnSession(requested)
        return requested
    }

    override fun ownerDecisionForBookingOpen(
        table: RTableRecord,
        acting: EmployeeRecord,
        roundRobin: Boolean,
    ): OwnerDecision =
        if (acting.role.isTerminal()) {
            rotatedTo(stationOwner(table, forEmployeeNumber = null, roundRobin = roundRobin), expectedNextEmployeeId = null)
        } else {
            notRotated(acting)
        }

    /** Spec §3: rows are checked top to bottom and the first match wins. */
    private fun stationOwner(
        table: RTableRecord,
        forEmployeeNumber: String?,
        roundRobin: Boolean,
    ): EmployeeRecord {
        if (table.isTakeaway || table.isVirtual) {
            throw PosException(
                PosErrorCode.STATION_TABLE_VIRTUAL,
                HttpStatusCode.Conflict,
                "An order station cannot open takeaway or virtual table ${table.tableNumber}",
            )
        }
        if (forEmployeeNumber != null) {
            throw requiresRotation("An order station cannot choose who owns table ${table.tableNumber}")
        }
        if (!roundRobin) {
            throw requiresRotation("An order station opens free table ${table.tableNumber} only with round-robin assignment on")
        }
        return rotationAssignmentService.pickInTransaction()
    }

    private fun requiresRotation(msg: String) =
        PosException(
            PosErrorCode.STATION_TABLE_REQUIRES_ROTATION,
            HttpStatusCode.Conflict,
            msg,
        )

    private fun employeeNotFound(idOrNumber: String) =
        PosException(
            PosErrorCode.EMPLOYEE_NOT_FOUND,
            HttpStatusCode.NotFound,
            "Employee '$idOrNumber' not found",
        )

    private fun terminalCannotOwnSession(employee: EmployeeRecord) =
        PosException(
            PosErrorCode.VALIDATION_FAILED,
            HttpStatusCode.BadRequest,
            "Terminal account ${employee.employeeNumber} cannot own a table session",
        )
}
