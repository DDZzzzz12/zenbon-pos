package org.example.project.features.openinghours.data.repository

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.ecr.db.EcrDatabases
import org.example.project.ecr.db.Opening_hours
import org.example.project.ecr.db.Opening_hours_override
import org.example.project.features.openinghours.domain.models.NewOpeningHoursOverride
import org.example.project.features.openinghours.domain.models.NewOpeningHoursSlot
import org.example.project.features.openinghours.domain.models.OpeningHoursOverrideChange
import org.example.project.features.openinghours.domain.models.OpeningHoursOverrideRecord
import org.example.project.features.openinghours.domain.models.OpeningHoursRecord
import org.example.project.features.openinghours.domain.repository.OpeningHoursRepository
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/**
 * [OpeningHoursRepository] on any [org.example.project.db.DatabaseEngine] (SQLite or PostgreSQL): one set of queries (`OpeningHours.sq`, `OpeningHoursOverride.sq`). Never opens a
 * transaction; the calling service owns it.
 *
 * [now] supplies `created_at`. It defaults to the host-zone clock, which is what the former Exposed repository
 * stamped; the column adapter truncates it to the microsecond the column keeps.
 */
class OpeningHoursRepositoryImpl(
    private val engine: DatabaseEngine,
    private val now: () -> LocalDateTime = ::hostZoneNow,
) : OpeningHoursRepository {
    private val database = EcrDatabases.create(engine.driver)
    private val slots = database.openingHoursQueries
    private val overrides = database.openingHoursOverrideQueries

    override fun getAll(shopId: Long): List<OpeningHoursRecord> = slots.selectAll(shopId).executeAsList().map { it.toRecord() }

    override fun getByDayOfWeek(
        dayOfWeek: Int,
        shopId: Long,
    ): List<OpeningHoursRecord> = slots.selectByDayOfWeek(dayOfWeek.toLong(), shopId).executeAsList().map { it.toRecord() }

    override fun createSlot(slot: NewOpeningHoursSlot): OpeningHoursRecord {
        slots.insert(slot.dayOfWeek.toLong(), slot.openTime, slot.closeTime, slot.isClosed, slot.shopId, now())
        val id = engine.sql.lastInsertId()
        return checkNotNull(slots.selectById(id).executeAsOneOrNull()) { "Opening hours slot $id vanished after its write" }.toRecord()
    }

    override fun deleteAll(shopId: Long) {
        slots.deleteAll(shopId)
    }

    override fun getOverrideById(id: Long): OpeningHoursOverrideRecord? = overrides.selectById(id).executeAsOneOrNull()?.toRecord()

    override fun getOverrideByDate(
        date: LocalDate,
        shopId: Long,
    ): OpeningHoursOverrideRecord? = overrides.selectByDate(date, shopId).executeAsOneOrNull()?.toRecord()

    override fun getOverridesByDateRange(
        startDate: LocalDate,
        endDate: LocalDate,
        shopId: Long,
    ): List<OpeningHoursOverrideRecord> = overrides.selectByDateRange(startDate, endDate, shopId).executeAsList().map { it.toRecord() }

    override fun createOverride(override: NewOpeningHoursOverride): OpeningHoursOverrideRecord {
        overrides.insert(
            override.date,
            override.openTime,
            override.closeTime,
            override.isClosed,
            override.reason,
            override.shopId,
            now(),
        )
        return checkNotNull(getOverrideByDate(override.date, override.shopId)) {
            "Opening hours override for ${override.date} vanished after its write"
        }
    }

    override fun updateOverride(
        id: Long,
        change: OpeningHoursOverrideChange,
    ): OpeningHoursOverrideRecord? {
        if (getOverrideById(id) == null) return null
        overrides.update(
            openTime = change.openTime,
            closeTime = change.closeTime,
            isClosed = change.isClosed,
            reason = change.reason,
            id = id,
        )
        return checkNotNull(getOverrideById(id)) { "Opening hours override $id vanished after its write" }
    }

    override fun deleteOverride(id: Long): Boolean {
        if (getOverrideById(id) == null) return false
        overrides.deleteById(id)
        return true
    }

    private fun Opening_hours.toRecord() =
        OpeningHoursRecord(
            id = id,
            dayOfWeek = day_of_week.toInt(),
            openTime = open_time,
            closeTime = close_time,
            isClosed = is_closed,
            shopId = shop_id,
            createdAt = created_at,
        )

    private fun Opening_hours_override.toRecord() =
        OpeningHoursOverrideRecord(
            id = id,
            overrideDate = override_date,
            openTime = open_time,
            closeTime = close_time,
            isClosed = is_closed,
            reason = reason,
            shopId = shop_id,
            createdAt = created_at,
        )
}

@OptIn(ExperimentalTime::class)
private fun hostZoneNow(): LocalDateTime = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())
