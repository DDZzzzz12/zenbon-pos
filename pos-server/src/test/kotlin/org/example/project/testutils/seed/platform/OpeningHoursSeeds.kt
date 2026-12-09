package org.example.project.testutils.seed.platform

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import org.example.project.features.openinghours.domain.models.NewOpeningHoursOverride
import org.example.project.features.openinghours.domain.models.NewOpeningHoursSlot
import org.example.project.features.openinghours.domain.models.OpeningHoursOverrideRecord
import org.example.project.features.openinghours.domain.models.OpeningHoursRecord
import org.example.project.features.openinghours.domain.repository.OpeningHoursRepository
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.testutils.seed.TestSeed

// Opening-hours fixtures on [TestSeed] (step 5 S4g), the TestDb twins of `TestData.createOpeningHours` and
// `createOpeningHoursOverride`: through `OpeningHoursRepository`, on [shopId] or else the first shop (one is created
// when there is none), as the old fixtures did.

fun TestSeed.openingHours(
    dayOfWeek: Int,
    openTime: LocalTime = LocalTime(10, 0),
    closeTime: LocalTime = LocalTime(22, 0),
    isClosed: Boolean = false,
    shopId: Long? = null,
): OpeningHoursRecord {
    val shop = shopId ?: firstShopId()
    return write { repository<OpeningHoursRepository>().createSlot(NewOpeningHoursSlot(dayOfWeek, openTime, closeTime, isClosed, shop)) }
}

fun TestSeed.openingHoursOverride(
    date: LocalDate,
    openTime: LocalTime? = null,
    closeTime: LocalTime? = null,
    isClosed: Boolean = true,
    reason: String? = null,
    shopId: Long? = null,
): OpeningHoursOverrideRecord {
    val shop = shopId ?: firstShopId()
    return write {
        repository<OpeningHoursRepository>().createOverride(NewOpeningHoursOverride(date, openTime, closeTime, isClosed, reason, shop))
    }
}

/** The first shop's id, a new shop's when there is none (as `ShopInfo.all().firstOrNull() ?: createShopInfo()`). */
fun TestSeed.firstShopId(): Long = read { repository<ShopInfoRepository>().first() }?.shopId ?: shop().shopId
