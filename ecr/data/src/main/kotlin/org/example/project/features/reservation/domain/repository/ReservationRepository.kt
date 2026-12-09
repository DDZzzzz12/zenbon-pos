package org.example.project.features.reservation.domain.repository

import kotlinx.datetime.LocalDate
import org.example.project.core.domain.enums.reservation.ReservationStatus
import org.example.project.features.reservation.domain.models.NewReservation
import org.example.project.features.reservation.domain.models.ReservationChange
import org.example.project.features.reservation.domain.models.ReservationRecord

/**
 * Reservations over a [org.example.project.db.DatabaseEngine]. Returns [ReservationRecord]s; never opens a
 * transaction (the calling service owns it) and never validates (the service does).
 */
interface ReservationRepository {
    fun findById(id: Long): ReservationRecord?

    /** The reservations of [date] (of [status] only, when given), ordered `reservation_time, id`; a null [limit] is unbounded. */
    fun listByDate(
        date: LocalDate,
        status: ReservationStatus?,
        limit: Int?,
        offset: Int,
    ): List<ReservationRecord>

    /**
     * Reservations whose guest name or phone contains [query], case-insensitively, ordered
     * `reservation_date DESC, reservation_time, id`; a null [limit] is unbounded.
     */
    fun search(
        query: String,
        limit: Int?,
        offset: Int,
    ): List<ReservationRecord>

    /** Inserts a `CONFIRMED` reservation with `created_at = updated_at = now` and returns the stored row. */
    fun create(new: NewReservation): ReservationRecord

    /** Writes [change] whole and stamps `updated_at`; `null` when [id] is unknown. */
    fun update(
        id: Long,
        change: ReservationChange,
    ): ReservationRecord?

    fun delete(id: Long): Boolean
}
