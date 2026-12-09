package org.example.project.features.zBon.data.service

import io.ktor.http.HttpStatusCode
import org.example.project.core.domain.dto.websocket.NotificationDto
import org.example.project.core.domain.enums.rTable.TableStatus
import org.example.project.core.error.PosErrorCode
import org.example.project.features.table.data.service.TableSessionLifecycle
import org.example.project.features.table.domain.repository.RTableRepository
import org.example.project.features.table.domain.repository.TableSessionRepository
import org.example.project.features.table.mapper.SessionCardRef
import org.example.project.features.table.mapper.TableStatusCards
import org.example.project.infrastructure.errors.PosException
import org.slf4j.LoggerFactory

/**
 * The Z-Bon closing's table and session release: refuses the closing while any open, non-training session holds an
 * OPEN item, ends every open session that holds none (table opened but nothing ordered, every item cancelled, a
 * session left behind by an old till), and frees every table the closing finds occupied, reserved or pointing at a
 * session. Returns the cards of the sessions it ended; the caller broadcasts them after its commit.
 *
 * Non-suspend; runs on the closing's write transaction, after `FiscalLocks.CASH_LEDGER`, and opens none.
 *
 * Row locks (Decision 9, TABLE before SESSION, each set in ascending id order): first every candidate table
 * (`RTableRepository.closingCandidateIds`: occupied, not FREE, or the table of an open session, since an orphaned
 * session's table can read FREE), then every open, non-training session. A session that opens after the first,
 * plain read does so on a table it made OCCUPIED, so it is among the locked candidates only if that read saw the
 * table occupied; otherwise its table's row is not held, and the per-table check below refuses the closing the way
 * it always has. A table transfer, which locks its tables in ascending order too, therefore cannot deadlock with a
 * closing.
 *
 * Writes go through SQL only (`TableSessionLifecycle`, `RTableRepository.reset`); the closing's later reads (the
 * completed-session stamp) see the rows these writes left.
 */
class ClosingTableRelease(
    private val tables: RTableRepository,
    private val sessions: TableSessionRepository,
    private val lifecycle: TableSessionLifecycle,
    private val cards: TableStatusCards,
) {
    private val logger = LoggerFactory.getLogger(ClosingTableRelease::class.java)

    /**
     * Runs the release and returns the cards of the sessions it ended, in session id order.
     *
     * @throws PosException 409 `ZBON_TABLES_OPEN` when an open, non-training session holds an OPEN item
     * @throws PosException 400 `VALIDATION_FAILED` when a locked table still points at an open session (a training
     *   session, or one opened since the plain read)
     */
    fun release(): List<NotificationDto.TableStatusUpdateDto> {
        val candidates = lockCandidateTables()
        val ended = endOpenSessions()
        freeTables(candidates)
        return ended
    }

    /** Locks every candidate table, ascending; returns their ids. */
    private fun lockCandidateTables(): List<Long> {
        val openSessionTableIds = sessions.openNonTraining().map { it.tableId }
        val candidates = tables.closingCandidateIds(openSessionTableIds)
        // Read in this snapshot, so each exists; a missing row would be a defect, not a table to skip.
        candidates.forEach { id -> check(tables.lockRow(id)) { "closing candidate table $id vanished before its lock" } }
        return candidates
    }

    /** Locks the open, non-training sessions, ascending; refuses on an OPEN item, else ends each and builds its card. */
    private fun endOpenSessions(): List<NotificationDto.TableStatusUpdateDto> {
        val open = sessions.openNonTraining().sortedBy { it.id }
        open.forEach { session -> check(sessions.lockRow(session.id)) { "open session ${session.id} vanished before its lock" } }
        return open.mapNotNull { session ->
            if (sessions.openItemIds(session.id).isNotEmpty()) throw tablesOpen(session.tableNumber)
            // No OPEN item = no unpaid business. It must not wedge the daily close
            // (E2E-2026-09-18 #3/#4): end it inside the closing's transaction.
            logger.info("ClosingTableRelease.release: ending abandoned session {} on table {}", session.id, session.tableNumber)
            lifecycle.completeIfNoOpenItems(session.id)?.let { ended ->
                val status = checkNotNull(tables.findById(ended.tableId)) { "session ${ended.id} points at missing table ${ended.tableId}" }.tableStatus
                cards.card(ended.tableId, status, ended.employeeId, SessionCardRef(ended.id, ended.startTime, isTraining = false))
            }
        }
    }

    /** Re-reads each candidate table, ascending, and frees it, or refuses while it points at an open session. */
    private fun freeTables(candidates: List<Long>) {
        candidates.forEach { id ->
            val table = checkNotNull(tables.findById(id)) { "locked table $id vanished" }
            val session = table.currentSession
            when {
                session == null -> if (table.tableStatus != TableStatus.FREE) tables.reset(id)
                session.completed -> {
                    tables.reset(id)
                    logger.warn("ClosingTableRelease.release: table {} is now free - session was completed", table.tableNumber)
                }
                else -> {
                    logger.warn(
                        "ClosingTableRelease.release: table {} is now occupied by session {} - cannot create Z-report",
                        table.tableNumber,
                        session.id,
                    )
                    throw PosException(
                        PosErrorCode.VALIDATION_FAILED,
                        HttpStatusCode.BadRequest,
                        "Table ${table.tableNumber} is now occupied by session ${session.id} - cannot create Z-report",
                    )
                }
            }
        }
    }

    private fun tablesOpen(tableNumber: String) =
        PosException(
            PosErrorCode.ZBON_TABLES_OPEN,
            HttpStatusCode.Conflict,
            "Table $tableNumber is occupied by open items - cannot create Z-report",
        )
}
