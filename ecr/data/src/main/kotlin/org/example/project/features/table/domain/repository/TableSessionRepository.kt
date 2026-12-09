package org.example.project.features.table.domain.repository

import org.example.project.features.table.domain.models.TableSessionFilter
import org.example.project.features.table.domain.models.TableSessionRecord
import java.util.UUID

/**
 * Table-session reads, the customer assignment and the session lifecycle's row writes over a
 * [org.example.project.db.DatabaseEngine]. Returns [TableSessionRecord]s; never opens a transaction (the calling
 * service owns it). The lifecycle rules over these writes are `TableSessionLifecycle`'s.
 */
interface TableSessionRepository {
    /**
     * A page of sessions, newest first (`table_session_id DESC`). The start-time window is inclusive on both
     * ends; [TableSessionFilter.endDate] applies only together with [TableSessionFilter.startDate].
     */
    fun list(
        filter: TableSessionFilter,
        limit: Int,
        offset: Int,
    ): List<TableSessionRecord>

    /** The sessions among [ids] that exist, by id. An empty [ids] runs no query. */
    fun byIds(ids: Collection<Long>): List<TableSessionRecord>

    fun findById(id: Long): TableSessionRecord?

    /** The ids of session [sessionId]'s OPEN order lines, ascending. */
    fun openItemIds(sessionId: Long): List<Long>

    /**
     * Sets the session's customer, delivery flag and delivery phone number; the delivery address is left as it
     * was. False when [id] is unknown.
     */
    fun assignCustomer(
        id: Long,
        customerId: UUID,
        delivery: Boolean,
        deliveryPhoneNumber: String?,
    ): Boolean

    /** Sets the session's delivery address; false when [id] is unknown. */
    fun setDeliveryAddress(
        id: Long,
        addressId: UUID,
    ): Boolean

    /** Clears the customer, delivery address and phone number and sets delivery to false; false when [id] is unknown. */
    fun clearCustomer(id: Long): Boolean

    /**
     * Takes the write lock of session [id]'s row and returns whether the session exists. A write that changes no
     * value (`UPDATE table_session SET completed = completed`), so it excludes every writer of the row, as the
     * `SELECT ... FOR UPDATE` it replaces (in the bill and the fiscal Z-Bon closing) did. Under REPEATABLE_READ
     * it raises a serialization failure when the row changed after the snapshot, and it does not refresh the
     * snapshot. A `TableSession` entity of the row cached in the same transaction stays exact.
     *
     * Lock order: TABLE before SESSION. `r_table` rows (`RTableRepository.lockRow`, ascending by id), the rotation
     * lock, `PlatformLocks.ORDER_ROTATION_CURSOR` (1003), `PlatformLocks.CONFIG_ROW_INSERT` (1004), then a session
     * row, and that only while its table's row is held.
     *
     * Runs on the caller's transaction and opens none; never call it through `tx.run`.
     */
    fun lockRow(id: Long): Boolean

    /** Table [tableId]'s open (not completed) session with the lowest id, or null. */
    fun activeByTable(tableId: Long): TableSessionRecord?

    /**
     * Inserts an open dine-in (`DINING`) session on [tableId] owned by [employeeId], started now, and returns its
     * id. Writes no table row: pointing the table at it is `RTableRepository.occupy`.
     */
    fun open(
        tableId: Long,
        employeeId: UUID,
        isTraining: Boolean,
    ): Long

    /** Completes session [id], ended now; a non-null [note] replaces the note. False when [id] is unknown. */
    fun complete(
        id: Long,
        note: String?,
    ): Boolean

    /**
     * Re-opens session [id]: not completed, no end time; every other column stays. Writes no table row: pointing the
     * table at it again is `RTableRepository.occupy`. False when [id] is unknown.
     */
    fun reopen(id: Long): Boolean

    /** Replaces session [id]'s note; false when [id] is unknown. */
    fun setNote(
        id: Long,
        note: String,
    ): Boolean

    /** Replaces session [id]'s `session_type` with [type]; false when [id] is unknown. */
    fun setSessionType(
        id: Long,
        type: String,
    ): Boolean

    /** Moves session [id] onto table [tableId], owned by [employeeId]; false when [id] is unknown. */
    fun moveToTable(
        id: Long,
        tableId: Long,
        employeeId: UUID,
    ): Boolean

    /**
     * The open sessions a Z-Bon closing has to settle: not completed or without an end time, and not training (a
     * training session never blocks a closing); by id.
     */
    fun openNonTraining(): List<TableSessionRecord>

    /** The ids of the completed sessions in no Z-Bon yet, training sessions included; ascending. */
    fun completedUnclosedIds(): List<Long>

    /** Sets `zbon_id` of exactly the sessions [ids] to [zBonId] and nothing else; returns the rows changed (repeated ids count once). */
    fun stampZBon(
        ids: Collection<Long>,
        zBonId: Long,
    ): Int

    /** The session with the lowest id, training or not, or null when there is none: the first closing's period starts on its day. */
    fun first(): TableSessionRecord?

    /** Number of sessions not completed, training sessions included (the update preflight's open-session count). */
    fun countOpen(): Long
}
