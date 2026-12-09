@file:OptIn(kotlin.time.ExperimentalTime::class)

package org.example.project.features.reservation.data.repository

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import org.example.project.core.domain.enums.reservation.ReservationStatus
import org.example.project.db.DatabaseEngine
import org.example.project.ecr.db.EcrDatabases
import org.example.project.ecr.db.Reservation_table_assignments
import org.example.project.features.reservation.domain.models.ReservationTableAssignmentRecord
import org.example.project.features.reservation.domain.repository.ReservationTableAssignmentRepository
import java.util.UUID
import kotlin.time.Clock
import kotlin.uuid.toJavaUuid
import kotlin.uuid.toKotlinUuid

/**
 * [ReservationTableAssignmentRepository] on any [DatabaseEngine] (SQLite or PostgreSQL): one set of queries (`ReservationTableAssignment.sq`). Never opens a transaction; the calling service
 * owns it.
 *
 * [now] supplies `assigned_at`; the default is the host clock in the host's zone, as the assignment has always
 * been stamped (the reservations themselves use `currentTimeStamp`).
 */
class ReservationTableAssignmentRepositoryImpl(
    private val engine: DatabaseEngine,
    private val now: () -> LocalDateTime = ::hostZoneNow,
) : ReservationTableAssignmentRepository {
    private val queries = EcrDatabases.create(engine.driver).reservationTableAssignmentQueries

    override fun listByReservation(reservationId: Long): List<ReservationTableAssignmentRecord> =
        queries.selectByReservation(reservationId).executeAsList().map { it.toRecord() }

    override fun listByReservations(ids: Collection<Long>): Map<Long, List<ReservationTableAssignmentRecord>> =
        ids
            .distinct()
            .chunked(ID_CHUNK)
            .flatMap { chunk -> queries.selectByReservations(chunk).executeAsList() }
            .map { it.toRecord() }
            .sortedBy { it.id }
            .groupBy { it.reservationId }

    override fun getOccupiedTableIds(
        date: LocalDate,
        startTime: LocalTime,
        endTime: LocalTime,
        excludeReservationId: Long?,
        defaultDurationMinutes: Int,
    ): Set<Long> =
        queries
            .selectBookedTables(date, NOT_OCCUPYING.map { it.name }, excludeReservationId)
            .executeAsList()
            .filter { booked ->
                val bookedEnd = addMinutes(booked.reservation_time, booked.duration_minutes?.toInt() ?: defaultDurationMinutes)
                booked.reservation_time < endTime && bookedEnd > startTime
            }.map { it.table_id }
            .toSet()

    override fun create(
        reservationId: Long,
        tableId: Long,
        groupNumber: Int,
        assignedBy: UUID,
    ): ReservationTableAssignmentRecord {
        queries.insert(
            reservation_id = reservationId,
            table_id = tableId,
            group_number = groupNumber.toLong(),
            assigned_by = assignedBy.toKotlinUuid(),
            assigned_at = now(),
        )
        val id = engine.sql.lastInsertId()
        return checkNotNull(queries.selectById(id).executeAsOneOrNull()?.toRecord()) { "Assignment $id vanished after its insert" }
    }

    override fun deleteByReservation(reservationId: Long): Int = queries.deleteByReservation(reservationId).value.toInt()

    /** [time] plus [minutes], capped at 23:59 when it would run past midnight. */
    private fun addMinutes(
        time: LocalTime,
        minutes: Int,
    ): LocalTime {
        val totalMinutes = time.hour * 60 + time.minute + minutes
        return if (totalMinutes >= MINUTES_PER_DAY) {
            LocalTime(23, 59)
        } else {
            LocalTime(totalMinutes / 60, totalMinutes % 60)
        }
    }

    private fun Reservation_table_assignments.toRecord() =
        ReservationTableAssignmentRecord(
            id = id,
            reservationId = reservation_id,
            tableId = table_id,
            groupNumber = group_number.toInt(),
            assignedBy = assigned_by.toJavaUuid(),
            assignedAt = assigned_at,
        )

    private companion object {
        /** Bind parameters per `IN` list, well under SQLite's variable limit. */
        const val ID_CHUNK = 500

        const val MINUTES_PER_DAY = 24 * 60

        /** Reservations in these states hold no table. */
        val NOT_OCCUPYING = listOf(ReservationStatus.CANCELLED, ReservationStatus.NO_SHOW, ReservationStatus.COMPLETED)
    }
}

/** The host clock in the host's zone: `assigned_at`'s clock today (parity; slice-2 follow-up 4). */
private fun hostZoneNow(): LocalDateTime = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())
