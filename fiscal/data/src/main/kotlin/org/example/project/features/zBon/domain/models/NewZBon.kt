package org.example.project.features.zBon.domain.models

import kotlinx.datetime.LocalDateTime
import java.util.UUID

/**
 * A `zbon` row to insert, as the closing opens it: the period, its number and its Stammdaten snapshots. Every amount
 * and count is inserted as zero (the closing sets them with `ZBonRecordRepository.setTotals`), as the
 * former entity repository's report create did. [endTime] and [createdAt] are the caller's clock (`currentTimeStamp()`, read
 * once each, as base); [zbonNummer] is the caller's `maxNummerOfShop(shop) ?: 0` plus one.
 *
 * [kassenStammdaten] null leaves the cash-register snapshot columns null ("never taken").
 */
data class NewZBon(
    val shopInfoId: Long,
    val employeeId: UUID,
    val startTime: LocalDateTime,
    val endTime: LocalDateTime,
    val createdAt: LocalDateTime,
    val zbonNummer: Long,
    val stammdaten: ZBonStammdaten,
    val kassenStammdaten: ZBonKassenStammdaten?,
)
