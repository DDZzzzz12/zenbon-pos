package org.example.project.features.table.data.service

import io.ktor.http.HttpStatusCode
import org.example.project.core.domain.enums.employee.isTerminal
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.rTable.TableStatus
import org.example.project.core.error.PosErrorCode
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.order.domain.repository.OrderItemRepository
import org.example.project.features.table.domain.models.RTableRecord
import org.example.project.features.table.domain.models.TableSessionRecord
import org.example.project.features.table.domain.repository.RTableRepository
import org.example.project.features.table.domain.repository.TableSessionRepository
import org.example.project.infrastructure.errors.PosException
import org.slf4j.LoggerFactory
import java.util.UUID

/**
 * The table-session lifecycle (open, complete, end, move) on records and shared SQL, the only one. It serves every
 * ecr caller, the bill completion (`BillServiceImpl.writeSale`), the counter voucher sale (`VoucherServiceImpl`) and
 * the fiscal Z-Bon closing (`ClosingTableRelease`) included. It lives in `:ecr-data` so that `:ecr-voucher`, which
 * `:ecr-server` depends on, and `:fiscal-server` can reach it. `TableSessionLifecycleContract` pins its rules on
 * every engine.
 *
 * Non-suspend; runs on the caller's write transaction and opens none. A caller that writes a session or table row
 * here must not rely on a copy of that row it read earlier in the same transaction: the copy does not see this
 * SQL write.
 *
 * Lock order (TABLE before SESSION), which every caller but one holds:
 *  1. `r_table` rows (`RTableRepository.lockRow`), ascending by id;
 *  2. the in-process rotation lock (`RotationAssignmentService.pickInTransaction`);
 *  3. `PlatformLocks.ORDER_ROTATION_CURSOR` (1003);
 *  4. `PlatformLocks.CONFIG_ROW_INSERT` (1004);
 *  5. `table_session` rows (`TableSessionRepository.lockRow`), each only while its table's row is held.
 *
 * Items 2–4 are taken only while holding the table row(s), so two transactions that meet on a session or the
 * cursor have already serialised on a table, or hold disjoint tables. Every method here assumes the caller holds
 * the row lock of each table it writes.
 *
 * The one exception is `OrderItemServiceImpl.cancelOrderItems`, deliberately, for parity with the cancel it
 * replaced: it takes no table row lock before [completeIfNoOpenItems]. Its guard is the REPEATABLE_READ snapshot
 * plus `OrderItemRepository.cancelOpen`, whose count it checks, so a line another transaction closed meanwhile
 * rolls the cancel back instead of being cancelled twice.
 */
class TableSessionLifecycle(
    private val sessions: TableSessionRepository,
    private val tables: RTableRepository,
    private val orderItems: OrderItemRepository,
) {
    private val logger = LoggerFactory.getLogger(TableSessionLifecycle::class.java)

    /**
     * Returns [table]'s open session, or starts one owned by [owner] (dine-in, started now, training from the
     * owner) and marks the table OCCUPIED by it.
     *
     * @return Pair of (wasCreated, session)
     * @throws IllegalStateException on a training-mode mismatch with the open session, or when a terminal
     *   account would own a new session
     */
    fun getOrCreate(
        table: RTableRecord,
        owner: EmployeeRecord,
    ): Pair<Boolean, TableSessionRecord> {
        val active = sessions.activeByTable(table.id)
        if (active != null) {
            if (active.isTraining != owner.trainingMode) {
                throw IllegalStateException(
                    "Training mode mismatch: employee training=${owner.trainingMode}, " +
                        "session training=${active.isTraining} on table ${table.tableNumber}",
                )
            }
            logger.debug("Reusing active session {} for table {}", active.id, table.id)
            return false to active
        }

        // Spec 2026-09-14 §4.2: the last line behind TableSessionOwnerPolicy. A terminal account (an order
        // station's shared terminal-device employee) never owns a NEW session; the policy answers every
        // legitimate case with a 409 before reaching here, so this only fires for a path that bypassed it.
        check(!owner.role.isTerminal()) {
            "A terminal account cannot own a new session on table ${table.tableNumber}; " +
                "sessions are opened through TableSessionOwnerPolicy"
        }
        val id = sessions.open(table.id, owner.id, owner.trainingMode)
        tables.occupy(table.id, id)
        logger.info("Created new session: {} for table {} by employee {}", id, table.tableNumber, owner.username)
        return true to session(id)
    }

    /**
     * The one closing rule: ends session [id] and frees its table when no order item is OPEN. Paid and cancelled
     * lines do not keep a session open. Returns the completed session, or null when the session is unknown, an
     * OPEN item remains or it was already completed.
     */
    fun completeIfNoOpenItems(id: Long): TableSessionRecord? {
        val session = sessions.findById(id) ?: return null
        if (session.completed || hasOpenItems(id)) return null
        return complete(id)
    }

    /**
     * Completes session [id] and frees its table.
     *
     * @throws NoSuchElementException if the session is not found
     * @throws IllegalStateException if the session is already completed or has open items
     */
    fun complete(id: Long): TableSessionRecord {
        val session = sessions.findById(id) ?: throw NoSuchElementException("Session not found: $id")
        if (session.completed) {
            logger.warn("Attempt to complete already completed session: {}", id)
            throw IllegalStateException("Session is already completed")
        }
        if (hasOpenItems(id)) throw IllegalStateException("Session has open order items")
        tables.reset(session.tableId)
        end(id)
        logger.info("Completed session: {}", id)
        return session(id)
    }

    /**
     * Ends session [id] (`TableSession.end`): completed, ended now, [note] written when given. Its table is reset
     * whenever it still points at this session OR is OCCUPIED, so a completed session is never left as a table's
     * current one.
     */
    fun end(
        id: Long,
        note: String? = null,
    ) {
        val session = session(id)
        sessions.complete(id, note)
        val table = checkNotNull(tables.findById(session.tableId)) { "session $id points at missing table ${session.tableId}" }
        if (table.currentSession?.id == id || table.tableStatus == TableStatus.OCCUPIED) tables.reset(table.id)
    }

    /**
     * Ends session [id], which its table no longer points at, without touching any table: completing it through the
     * closing rule would reset the table, and with it a session another till opened since. Nothing to do when it is
     * unknown or already completed, the normal case.
     *
     * @throws PosException 409 TABLE_HAS_ACTIVE_SESSION when the session still has an OPEN item
     */
    fun completeDetached(id: Long) {
        val session = sessions.findById(id) ?: return
        if (session.completed) return
        if (hasOpenItems(id)) {
            throw PosException(
                PosErrorCode.TABLE_HAS_ACTIVE_SESSION,
                HttpStatusCode.Conflict,
                "Session $id still has open items — session not deleted",
            )
        }
        sessions.complete(id, note = null)
    }

    /**
     * Moves session [sessionId] from table [from] to table [to], owned by [employeeId]: [from] becomes FREE, [to]
     * OCCUPIED by the session. The caller holds both tables' row locks.
     */
    fun moveSession(
        sessionId: Long,
        from: Long,
        to: Long,
        employeeId: UUID,
    ) {
        check(sessions.moveToTable(sessionId, to, employeeId)) { "Session not found: $sessionId" }
        tables.reset(from)
        tables.occupy(to, sessionId)
    }

    private fun hasOpenItems(sessionId: Long): Boolean = orderItems.bySession(sessionId, ItemStatus.OPEN).isNotEmpty()

    private fun session(id: Long): TableSessionRecord = sessions.findById(id) ?: throw NoSuchElementException("Session not found: $id")
}
