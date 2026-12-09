package org.example.project.features.openinghours.domain.repository

import kotlinx.datetime.LocalDate
import org.example.project.features.openinghours.domain.models.NewOpeningHoursOverride
import org.example.project.features.openinghours.domain.models.NewOpeningHoursSlot
import org.example.project.features.openinghours.domain.models.OpeningHoursOverrideChange
import org.example.project.features.openinghours.domain.models.OpeningHoursOverrideRecord
import org.example.project.features.openinghours.domain.models.OpeningHoursRecord

/**
 * Opening-hours data access. Never opens a transaction; callers run it inside their own. Weekly slots come
 * ordered by day and then insertion order (id); overrides by date.
 */
interface OpeningHoursRepository {
    fun getAll(shopId: Long): List<OpeningHoursRecord>

    /** One day's slots in insertion order. */
    fun getByDayOfWeek(
        dayOfWeek: Int,
        shopId: Long,
    ): List<OpeningHoursRecord>

    fun createSlot(slot: NewOpeningHoursSlot): OpeningHoursRecord

    fun deleteAll(shopId: Long)

    fun getOverrideById(id: Long): OpeningHoursOverrideRecord?

    fun getOverrideByDate(
        date: LocalDate,
        shopId: Long,
    ): OpeningHoursOverrideRecord?

    /** Overrides from [startDate] to [endDate], both inclusive, ordered by date. */
    fun getOverridesByDateRange(
        startDate: LocalDate,
        endDate: LocalDate,
        shopId: Long,
    ): List<OpeningHoursOverrideRecord>

    /** A second override for the same date and shop is a unique violation. */
    fun createOverride(override: NewOpeningHoursOverride): OpeningHoursOverrideRecord

    /** Writes [change] whole; null when [id] is unknown. */
    fun updateOverride(
        id: Long,
        change: OpeningHoursOverrideChange,
    ): OpeningHoursOverrideRecord?

    /** True when a row went, false when [id] is unknown. */
    fun deleteOverride(id: Long): Boolean
}
