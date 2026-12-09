package org.example.project.features.order.domain.service

import org.example.project.core.domain.dto.employee.EmployeeDto
import org.example.project.core.domain.dto.rotation.RotationDto
import org.example.project.features.employee.domain.models.EmployeeRecord

/**
 * Picks the next employee in round-robin order for the round-robin order rule.
 * Persists the cursor across calls so two consecutive picks return different
 * employees (modulo pool wrap).
 */
interface RotationAssignmentService {
    /**
     * Pick the next employee in round-robin order from the active rotation pool and advance the persistent
     * cursor, on the CALLER's transaction: the pick commits or rolls back with it. Non-suspend and opens no
     * transaction, so it can run inside a table open's or an order's `tx.run` block.
     *
     * Lock order: the caller already holds the `r_table` row lock(s); this takes the in-process rotation lock
     * (released before it returns), then `PlatformLocks.ORDER_ROTATION_CURSOR` (1003, held to the caller's
     * commit) and, when the cursor row is missing, `PlatformLocks.CONFIG_ROW_INSERT` (1004).
     *
     * @throws org.example.project.infrastructure.errors.PosException with
     *         [org.example.project.core.error.PosErrorCode.ROTATION_POOL_EMPTY] when no
     *         active employee is in the rotation pool.
     */
    fun pickInTransaction(): EmployeeRecord

    /**
     * [pickInTransaction] in its own write transaction (or joined to an open one), as a response. Only
     * tests call it; it is serialised only by `PlatformLocks.ORDER_ROTATION_CURSOR` (1003).
     *
     * @return [EmployeeDto.EmployeeResponseDto] of the picked employee
     * @throws org.example.project.infrastructure.errors.PosException with
     *         [org.example.project.core.error.PosErrorCode.ROTATION_POOL_EMPTY] when no
     *         active employee is in the rotation pool.
     */
    suspend fun pickNextEmployee(): EmployeeDto.EmployeeResponseDto

    /**
     * The employee the next [pickNextEmployee] would return, without advancing the cursor, taking any
     * lock or writing anything.
     *
     * @return null when round-robin assignment is off or the rotation pool is empty
     */
    suspend fun peekNext(): RotationDto.EmployeeRefDto?
}
