package org.example.project.features.reservation.domain.repository

import kotlinx.datetime.LocalDate
import org.example.project.features.reservation.domain.models.NewReservationRule
import org.example.project.features.reservation.domain.models.ReservationRuleChange
import org.example.project.features.reservation.domain.models.ReservationRuleRecord

/** Reservation rules, one per date. Runs inside the calling service's transaction; never opens one. */
interface ReservationRuleRepository {
    fun findById(id: Long): ReservationRuleRecord?

    fun findByDate(date: LocalDate): ReservationRuleRecord?

    /** Rules from [startDate] to [endDate], both inclusive, ordered by date. */
    fun listByDateRange(
        startDate: LocalDate,
        endDate: LocalDate,
    ): List<ReservationRuleRecord>

    /** Inserts the rule; a second rule for the same date violates the unique index. */
    fun create(new: NewReservationRule): ReservationRuleRecord

    /** Writes [change] whole and keeps `created_at`; null when no rule has [id]. */
    fun update(
        id: Long,
        change: ReservationRuleChange,
    ): ReservationRuleRecord?

    /** True when a rule was deleted. */
    fun delete(id: Long): Boolean
}
