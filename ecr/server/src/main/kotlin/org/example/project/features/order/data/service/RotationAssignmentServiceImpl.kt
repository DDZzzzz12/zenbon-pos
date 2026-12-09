package org.example.project.features.order.data.service

import io.ktor.http.HttpStatusCode
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.config.OrderRotationCursorStore
import org.example.project.core.domain.dto.employee.EmployeeDto
import org.example.project.core.domain.dto.rotation.RotationDto
import org.example.project.core.error.PosErrorCode
import org.example.project.db.Transactor
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.employee.domain.repository.EmployeeInfoRepository
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.employee.domain.repository.PermissionGroupRepository
import org.example.project.features.employee.mapper.toEmployeeResponse
import org.example.project.features.order.domain.service.RotationAssignmentService
import org.example.project.features.order.domain.service.nextInRotation
import org.example.project.infrastructure.errors.PosException
import org.slf4j.LoggerFactory
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Picks the next employee from the active rotation pool using round-robin order.
 *
 * The cursor is read from its database row under `PlatformLocks.ORDER_ROTATION_CURSOR` and written back in
 * the caller's transaction ([OrderRotationCursorStore]), so a pick never builds on a value another
 * transaction cannot see — reading it from the shared configuration cache let two same-second station opens
 * go to one waiter (emu20 NOTE-r). The process-wide [rotationLock] additionally serializes the
 * read→compute→write in this process, including opens of different tables at the same instant. After the
 * pool wraps, picks restart from the beginning.
 */
class RotationAssignmentServiceImpl(
    private val employeeRepository: EmployeeRepository,
    private val configManager: IShopConfigurationManager,
    private val permissionGroups: PermissionGroupRepository,
    private val employeeInfoRepository: EmployeeInfoRepository,
    private val cursor: OrderRotationCursorStore,
    private val tx: Transactor,
) : RotationAssignmentService {
    private val logger = LoggerFactory.getLogger(RotationAssignmentServiceImpl::class.java)

    override fun pickInTransaction(): EmployeeRecord =
        rotationLock.withLock {
            val pool = employeeRepository.getActiveRotationPool()
            if (pool.isEmpty()) {
                throw PosException(
                    PosErrorCode.ROTATION_POOL_EMPTY,
                    HttpStatusCode.Conflict,
                    "Rotation pool is empty — no active non-terminal employee is in the rotation pool",
                )
            }

            val last = cursor.lockedRead()
            val pickedId = checkNotNull(nextInRotation(pool.map { it.id }, last)) { "pool is non-empty" }
            val picked = pool.first { it.id == pickedId }

            cursor.write(picked.id)
            logger.info("pickInTransaction: round-robin picked employee={}", picked.employeeNumber)
            picked
        }

    /**
     * [pickInTransaction] in its own write transaction, as a response. Only tests call it; production picks run
     * inside a table open's or an order's transaction. Two concurrent calls are serialised only by
     * `PlatformLocks.ORDER_ROTATION_CURSOR` (1003), held to this transaction's commit: the in-process
     * [rotationLock] is released before the pick returns.
     */
    override suspend fun pickNextEmployee(): EmployeeDto.EmployeeResponseDto =
        tx.run(write = true) {
            val picked = pickInTransaction()
            picked.toEmployeeResponse(permissionGroups.groupCodesOf(listOf(picked.id))[picked.id])
        }

    /**
     * Read-only twin of [pickNextEmployee]: same pool, same [nextInRotation] rule, but the cursor is read
     * without the cursor lock (and never created) and nothing is written, so it takes no [rotationLock] — the
     * lock-order rules apply only to the writing pick. The answer may be stale by the time it is shown.
     */
    override suspend fun peekNext(): RotationDto.EmployeeRefDto? {
        if (!configManager.isRoundRobinAssignment()) return null
        val last = configManager.peekOrderRotationCursor()
        return tx.run {
            val pool = employeeRepository.getActiveRotationPool()
            val nextId = nextInRotation(pool.map { it.id }, last) ?: return@run null
            val next = pool.first { it.id == nextId }
            RotationDto.EmployeeRefDto(
                employeeId = nextId.toString(),
                employeeNumber = next.employeeNumber,
                displayName = employeeInfoRepository.getEmployeeInfoByEmployeeId(nextId)?.firstName,
            )
        }
    }

    companion object {
        /**
         * Process-wide lock serializing all rotation picks (single-process POS server). A blocking lock, taken
         * and released inside [pickInTransaction], which never suspends, so it is always released by the
         * thread that took it; `ORDER_ROTATION_CURSOR` (1003) stays held to the caller's commit.
         *
         * Lock order: acquired AFTER the `r_table` row lock(s) (`RTableRepository.lockRow`) and BEFORE 1003, then
         * `CONFIG_ROW_INSERT` (1004). Never invert these.
         */
        private val rotationLock = ReentrantLock()
    }
}
