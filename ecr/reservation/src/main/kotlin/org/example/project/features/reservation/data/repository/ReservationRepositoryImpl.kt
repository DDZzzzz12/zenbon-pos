package org.example.project.features.reservation.data.repository

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.reservation.ReservationStatus
import org.example.project.db.DatabaseEngine
import org.example.project.ecr.db.EcrDatabases
import org.example.project.ecr.db.Reservations
import org.example.project.features.reservation.domain.models.NewReservation
import org.example.project.features.reservation.domain.models.ReservationChange
import org.example.project.features.reservation.domain.models.ReservationRecord
import org.example.project.features.reservation.domain.repository.ReservationRepository
import org.example.project.utils.formatter.currentTimeStamp
import kotlin.uuid.toJavaUuid
import kotlin.uuid.toKotlinUuid

/**
 * [ReservationRepository] on any [DatabaseEngine] (SQLite or PostgreSQL): one
 * set of queries (`Reservation.sq`). Never opens a transaction; the calling service owns it.
 *
 * [now] supplies `created_at`/`updated_at`; the column adapter truncates it to the microsecond the column keeps.
 */
class ReservationRepositoryImpl(
    private val engine: DatabaseEngine,
    private val now: () -> LocalDateTime = ::currentTimeStamp,
) : ReservationRepository {
    private val queries = EcrDatabases.create(engine.driver).reservationQueries

    override fun findById(id: Long): ReservationRecord? = queries.selectById(id).executeAsOneOrNull()?.toRecord()

    override fun listByDate(
        date: LocalDate,
        status: ReservationStatus?,
        limit: Int?,
        offset: Int,
    ): List<ReservationRecord> =
        queries
            .selectByDate(date, status?.name, pageSize(limit), offset.toLong())
            .executeAsList()
            .map { it.toRecord() }

    override fun search(
        query: String,
        limit: Int?,
        offset: Int,
    ): List<ReservationRecord> =
        queries
            .search("%${query.lowercase()}%", pageSize(limit), offset.toLong())
            .executeAsList()
            .map { it.toRecord() }

    override fun create(new: NewReservation): ReservationRecord {
        val stamp = now()
        queries.insert(
            customer_id = new.customerId?.toKotlinUuid(),
            guest_name = new.guestName,
            guest_phone = new.guestPhone,
            party_size = new.partySize.toLong(),
            reservation_date = new.reservationDate,
            reservation_time = new.reservationTime,
            duration_minutes = new.durationMinutes?.toLong(),
            status = ReservationStatus.CONFIRMED.name,
            notes = new.notes,
            created_by = new.createdBy.toKotlinUuid(),
            updated_by = null,
            created_at = stamp,
            updated_at = stamp,
            table_groups = new.tableGroups.toLong(),
            max_tables_per_group = new.maxTablesPerGroup?.toLong(),
            location_preference = new.locationPreference,
        )
        val id = engine.sql.lastInsertId()
        return checkNotNull(findById(id)) { "Reservation $id vanished after its insert" }
    }

    override fun update(
        id: Long,
        change: ReservationChange,
    ): ReservationRecord? {
        val updated =
            queries
                .update(
                    customerId = change.customerId?.toKotlinUuid(),
                    guestName = change.guestName,
                    guestPhone = change.guestPhone,
                    partySize = change.partySize.toLong(),
                    reservationDate = change.reservationDate,
                    reservationTime = change.reservationTime,
                    durationMinutes = change.durationMinutes?.toLong(),
                    status = change.status.name,
                    notes = change.notes,
                    updatedBy = change.updatedBy?.toKotlinUuid(),
                    updatedAt = now(),
                    tableGroups = change.tableGroups.toLong(),
                    maxTablesPerGroup = change.maxTablesPerGroup?.toLong(),
                    locationPreference = change.locationPreference,
                    id = id,
                ).value
        if (updated == 0L) return null
        return findById(id)
    }

    override fun delete(id: Long): Boolean = queries.deleteById(id).value > 0

    /** A null limit is unbounded: `LIMIT Int.MAX_VALUE`, which returns the same rows as no limit. */
    private fun pageSize(limit: Int?): Long = (limit ?: Int.MAX_VALUE).toLong()

    private fun Reservations.toRecord() =
        ReservationRecord(
            id = id,
            customerId = customer_id?.toJavaUuid(),
            guestName = guest_name,
            guestPhone = guest_phone,
            partySize = party_size.toInt(),
            reservationDate = reservation_date,
            reservationTime = reservation_time,
            durationMinutes = duration_minutes?.toInt(),
            status = ReservationStatus.valueOf(status),
            notes = notes,
            createdBy = created_by.toJavaUuid(),
            updatedBy = updated_by?.toJavaUuid(),
            createdAt = created_at,
            updatedAt = updated_at,
            tableGroups = table_groups.toInt(),
            maxTablesPerGroup = max_tables_per_group?.toInt(),
            locationPreference = location_preference,
        )
}
