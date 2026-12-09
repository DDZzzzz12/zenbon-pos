package org.example.project.features.table.domain.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.features.table.domain.models.RTableFilter
import org.example.project.features.table.domain.models.RTableRecord
import org.example.project.features.table.domain.models.RTableValues
import org.example.project.features.table.domain.models.ReservableTableRecord
import org.example.project.features.table.domain.models.TablePositionChange
import org.example.project.money.Decimal

/**
 * Restaurant tables (`r_table`): records from shared queries on any engine. Never opens a transaction: every
 * method runs inside the caller's. Validation (duplicate number, location type) is the service's; a write that
 * breaks a constraint throws the engine's exception. Exceptions propagate to the service layer.
 *
 * The sync stamp `created_at` ([RTableRecord.updatedAt]) is set by [create], [update], [updatePositions],
 * [deactivate] and [touch], never by [markSystem], [occupy] or [reset].
 */
interface RTableRepository {
    /**
     * Tables matching [filter], ordered by `table_id`. [limit] applies only when [offset] is null or positive:
     * an [offset] of 0 or below returns every matching table (the historical page behaviour). A negative
     * [limit] is no limit.
     */
    fun list(
        filter: RTableFilter,
        limit: Int?,
        offset: Int?,
    ): List<RTableRecord>

    fun findById(id: Long): RTableRecord?

    /** The tables among [ids] that exist, by id. An empty [ids] runs no query. */
    fun byIds(ids: Collection<Long>): List<RTableRecord>

    fun findByNumber(tableNumber: String): RTableRecord?

    /** Tables whose sync stamp (`created_at`) is strictly after [since], without virtual location types; ordered by `table_id`. */
    fun updatedAfter(since: LocalDateTime): List<RTableRecord>

    /**
     * Tables whose number contains [query] as a literal, case-sensitive substring (`%` and `_` are plain
     * characters), without virtual location types, active ones only unless [includeInactive]. Ordered exact
     * match first, then prefix, then the rest (both compared ignoring case), `table_id` within each; at most
     * [limit].
     */
    fun search(
        query: String,
        limit: Int,
        includeInactive: Boolean,
    ): List<RTableRecord>

    /**
     * The open amount of each session in [sessionIds]: the exact sum of its OPEN lines' `final_price`. A
     * session without an OPEN line is absent. An empty [sessionIds] runs no query.
     */
    fun openAmounts(sessionIds: Collection<Long>): Map<Long, Decimal>

    /**
     * Takes the write lock of table [id]'s row and returns whether the table exists. A write that changes no
     * value (`UPDATE r_table SET table_status = table_status`), so it excludes every writer of the row, exactly
     * as the `SELECT ... FOR UPDATE` it replaces (the fiscal Z-Bon closing's included) did: a second transaction
     * locking the same table blocks until the first commits or rolls back, then reads the committed row. A
     * different table does not block. On SQLite writers are already serialised at `BEGIN`.
     *
     * Because the statement writes no value, an `RTable` entity of the row cached in the same transaction
     * stays exact: this is the one sanctioned SQL write next to an ORM write of the same row in one
     * transaction. Under REPEATABLE_READ it raises a serialization failure when the row changed after the
     * snapshot, as `FOR UPDATE` does, and it does not refresh the snapshot.
     *
     * Lock order: TABLE before SESSION.
     *  1. `r_table` rows (this), several in ascending id order;
     *  2. the in-process rotation lock (`RotationAssignmentService.pickInTransaction`);
     *  3. `PlatformLocks.ORDER_ROTATION_CURSOR` (1003);
     *  4. `PlatformLocks.CONFIG_ROW_INSERT` (1004);
     *  5. `table_session` rows (`TableSessionRepository.lockRow`), each only while its table's row is held.
     * Items 2–4 are taken only while holding the table row(s).
     *
     * Runs on the caller's transaction and opens none; never call it through `tx.run`.
     */
    fun lockRow(id: Long): Boolean

    /** Inserts an active table without a session, stamped now; the id is the generated one. */
    fun create(
        values: RTableValues,
        isSystem: Boolean = false,
    ): RTableRecord

    /** Writes every value of [values] and stamps the row; `null` when [id] is unknown. */
    fun update(
        id: Long,
        values: RTableValues,
    ): RTableRecord?

    /** Writes each change's geometry and stamps the row; an unknown table id is skipped. Returns how many rows changed. */
    fun updatePositions(changes: List<TablePositionChange>): Int

    /** The soft delete: clears `is_active` and stamps the row, which stays. `false` when [id] is unknown. */
    fun deactivate(id: Long): Boolean

    /** Flags table [id] as a system record (the VOUCHER table); `false` when [id] is unknown. */
    fun markSystem(id: Long): Boolean

    /** The table with the lowest id on location type [locationTypeId], or `null`. */
    fun firstByLocationType(locationTypeId: Long): RTableRecord?

    /**
     * Active tables with a seat count whose location type is neither virtual nor takeaway: the tables a
     * reservation can be seated at, ordered by `table_id`.
     */
    fun reservableTables(): List<ReservableTableRecord>

    /**
     * Ids of the tables whose `current_table_session_id` is set, whatever the state of that session: completed
     * included, which is what the session repair looks for.
     */
    fun tableIdsWithCurrentSession(): Set<Long>

    /**
     * The tables among [ids] in any state (inactive, virtual, without seats), keyed by id; an unknown id is
     * absent. For validation and display.
     */
    fun reservableTablesByIds(ids: Collection<Long>): Map<Long, ReservableTableRecord>

    /**
     * Marks table [id] OCCUPIED by session [sessionId]; the sync stamp stays, as the entity's `startSession` left
     * it. False when [id] is unknown.
     */
    fun occupy(
        id: Long,
        sessionId: Long,
    ): Boolean

    /** Marks table [id] FREE without a session; the sync stamp stays. False when [id] is unknown. */
    fun reset(id: Long): Boolean

    /**
     * Stamps table [id]'s sync column (`created_at = now`) and nothing else: the "write the locked row" of the
     * REPEATABLE_READ order and transfer paths, which turns an overlapping row lock into a write-write conflict.
     * False when [id] is unknown.
     */
    fun touch(id: Long): Boolean

    /**
     * The tables a Z-Bon closing locks and inspects: every table pointing at a session (in any state) or not FREE, and
     * every existing table among [openSessionTableIds] (an orphaned session's table can read FREE); ascending, each
     * once. An unknown id is left out.
     */
    fun closingCandidateIds(openSessionTableIds: Collection<Long>): List<Long>

    /** Number of tables, active, inactive and system ones alike (the setup status). */
    fun count(): Long

    /** Hard-deletes every table (the system reset); fails on a table a session still references. */
    fun deleteAll()
}
