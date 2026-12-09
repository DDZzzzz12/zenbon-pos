package org.example.project.features.reservation.domain.repository

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import org.example.project.features.reservation.domain.models.ReservationTableAssignmentRecord
import java.util.UUID

/**
 * Table assignments of reservations over a [org.example.project.db.DatabaseEngine]. Returns
 * [ReservationTableAssignmentRecord]s ordered by id; never opens a transaction (the calling service owns it).
 */
interface ReservationTableAssignmentRepository {
    fun listByReservation(reservationId: Long): List<ReservationTableAssignmentRecord>

    /** The assignments of [ids], grouped by reservation id; a reservation without assignments is absent. */
    fun listByReservations(ids: Collection<Long>): Map<Long, List<ReservationTableAssignmentRecord>>

    /**
     * Tables assigned to a live reservation of [date] (not `CANCELLED`, `NO_SHOW` or `COMPLETED`, nor
     * [excludeReservationId]) whose time window overlaps `[startTime, endTime)`. A reservation without a
     * duration lasts [defaultDurationMinutes]; a window running past midnight ends at 23:59.
     */
    fun getOccupiedTableIds(
        date: LocalDate,
        startTime: LocalTime,
        endTime: LocalTime,
        excludeReservationId: Long? = null,
        defaultDurationMinutes: Int = 120,
    ): Set<Long>

    /** Inserts an assignment with `assigned_at = now` and returns the stored row. */
    fun create(
        reservationId: Long,
        tableId: Long,
        groupNumber: Int,
        assignedBy: UUID,
    ): ReservationTableAssignmentRecord

    /** Deletes every assignment of [reservationId]; returns how many. */
    fun deleteByReservation(reservationId: Long): Int
}
