package org.example.project.features.reservation.data.repository

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.reservation.ReservationRuleType
import org.example.project.db.DatabaseEngine
import org.example.project.ecr.db.EcrDatabases
import org.example.project.ecr.db.Reservation_rules
import org.example.project.features.reservation.domain.models.NewReservationRule
import org.example.project.features.reservation.domain.models.ReservationRuleChange
import org.example.project.features.reservation.domain.models.ReservationRuleRecord
import org.example.project.features.reservation.domain.repository.ReservationRuleRepository
import org.example.project.utils.formatter.currentTimeStamp

/**
 * [ReservationRuleRepository] on any [DatabaseEngine] (SQLite or PostgreSQL): one
 * set of queries (`ReservationRule.sq`). Never opens a transaction; the calling service owns it.
 *
 * [now] supplies `created_at`; the column adapter truncates it to the microsecond the column keeps.
 */
class ReservationRuleRepositoryImpl(
    engine: DatabaseEngine,
    private val now: () -> LocalDateTime = ::currentTimeStamp,
) : ReservationRuleRepository {
    private val queries = EcrDatabases.create(engine.driver).reservationRuleQueries

    override fun findById(id: Long): ReservationRuleRecord? = queries.selectById(id).executeAsOneOrNull()?.toRecord()

    override fun findByDate(date: LocalDate): ReservationRuleRecord? = queries.selectByDate(date).executeAsOneOrNull()?.toRecord()

    override fun listByDateRange(
        startDate: LocalDate,
        endDate: LocalDate,
    ): List<ReservationRuleRecord> = queries.selectByDateRange(startDate, endDate).executeAsList().map { it.toRecord() }

    override fun create(new: NewReservationRule): ReservationRuleRecord {
        queries.insert(
            rule_date = new.ruleDate,
            rule_type = new.ruleType.name,
            duration_minutes = new.durationMinutes?.toLong(),
            time_slots = new.timeSlots,
            start_time = new.startTime,
            end_time = new.endTime,
            created_at = now(),
        )
        return checkNotNull(findByDate(new.ruleDate)) { "Reservation rule for ${new.ruleDate} vanished after its insert" }
    }

    override fun update(
        id: Long,
        change: ReservationRuleChange,
    ): ReservationRuleRecord? {
        val updated =
            queries
                .update(
                    ruleType = change.ruleType.name,
                    durationMinutes = change.durationMinutes?.toLong(),
                    timeSlots = change.timeSlots,
                    startTime = change.startTime,
                    endTime = change.endTime,
                    id = id,
                ).value
        if (updated == 0L) return null
        return findById(id)
    }

    override fun delete(id: Long): Boolean = queries.deleteById(id).value > 0

    private fun Reservation_rules.toRecord() =
        ReservationRuleRecord(
            id = id,
            ruleDate = rule_date,
            ruleType = ReservationRuleType.valueOf(rule_type),
            durationMinutes = duration_minutes?.toInt(),
            timeSlots = time_slots,
            startTime = start_time,
            endTime = end_time,
            createdAt = created_at,
        )
}
