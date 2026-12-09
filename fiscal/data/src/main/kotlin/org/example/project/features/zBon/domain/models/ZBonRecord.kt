package org.example.project.features.zBon.domain.models

import kotlinx.datetime.LocalDateTime
import java.math.BigDecimal
import java.util.UUID

/**
 * One `zbon` row: a Kassenabschluss. One field per `ZBonTable` column, named after its Kotlin property; every amount
 * is at the column scale (4).
 *
 * The `stamm*` fields are the closing's Stammdaten snapshots and are null when none was taken: [stammName] is the
 * discriminator of the shop snapshot ([ZBonStammdaten]), [stammKasseSnapshotAt] that of the cash-register snapshot
 * ([ZBonKassenStammdaten]). The terminals of the cash-register snapshot are `zbon_stamm_terminals` rows
 * ([ZBonStammTerminalRecord]).
 */
data class ZBonRecord(
    val id: Long,
    val shopInfoId: Long,
    val employeeId: UUID,
    val startTime: LocalDateTime,
    val endTime: LocalDateTime,
    val cancelledAmount: BigDecimal,
    val totalDiscounts: BigDecimal,
    val totalPromotions: BigDecimal,
    val totalPosRevenue: BigDecimal,
    val totalReceivableCleared: BigDecimal,
    val adminTipRevenue: BigDecimal,
    val openingBalance: BigDecimal,
    val expenses: BigDecimal,
    val cashRevenue: BigDecimal,
    val closingBalance: BigDecimal,
    val createdAt: LocalDateTime,
    val trainingRevenue: BigDecimal,
    val trainingBillCount: Int,
    val refundAmount: BigDecimal,
    val stornoBillCount: Int,
    val rebookStornoCount: Int,
    val rebookStornoAmount: BigDecimal,
    val zbonNummer: Long,
    val stammName: String?,
    val stammStrasse: String?,
    val stammPlz: String?,
    val stammOrt: String?,
    val stammLand: String?,
    val stammStnr: String?,
    val stammUstId: String?,
    val stammKasseSnapshotAt: LocalDateTime?,
    val stammKasseBrand: String?,
    val stammKasseModell: String?,
    val stammKasseSwBrand: String?,
    val stammKasseSwVersion: String?,
)
