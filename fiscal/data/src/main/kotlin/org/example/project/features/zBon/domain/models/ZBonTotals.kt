package org.example.project.features.zBon.domain.models

import kotlinx.datetime.LocalDateTime
import java.math.BigDecimal

/**
 * Every `zbon` column the closing assigns after the row is inserted: the figures, the cash-book balances and the
 * final [endTime]. Amounts are stored at the column scale (4).
 */
data class ZBonTotals(
    val cancelledAmount: BigDecimal,
    val refundAmount: BigDecimal,
    val stornoBillCount: Int,
    val rebookStornoCount: Int,
    val rebookStornoAmount: BigDecimal,
    val trainingRevenue: BigDecimal,
    val trainingBillCount: Int,
    val totalReceivableCleared: BigDecimal,
    val totalPosRevenue: BigDecimal,
    val adminTipRevenue: BigDecimal,
    val totalDiscounts: BigDecimal,
    val totalPromotions: BigDecimal,
    val openingBalance: BigDecimal,
    val expenses: BigDecimal,
    val cashRevenue: BigDecimal,
    val closingBalance: BigDecimal,
    val endTime: LocalDateTime,
)
