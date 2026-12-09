package org.example.project.features.zBon.domain

import org.example.project.features.bill.domain.models.ClosingPromotionRow
import org.example.project.utils.toBigDecimal
import java.math.BigDecimal

/**
 * The Z-Bon closing's per-promotion breakdown (Decision 11: money is never summed in SQL), reduced in Kotlin from the
 * rows `BillPromotionRepository.ofClosing` reads.
 *
 * Grouped by (promotion id, promotion name, discount type), the key of the `GROUP BY` the closing ran before. Each
 * group's [Total.timesApplied] is its row count and [Total.totalDeducted] the exact [BigDecimal] sum of its
 * `deducted_amount`s at column scale 4 — what PostgreSQL's `SUM(numeric(19,4))` returns. Groups come by ascending
 * promotion id, then name, then discount type; the `GROUP BY` had no `ORDER BY`, so this order is new.
 *
 * The old query read a null `SUM` as zero; that cannot happen here, because a group exists only with at least one
 * row and `deducted_amount` is NOT NULL, so no such fallback is kept.
 */
object ZBonPromotionTotals {
    /** One promotion's line of a closing: granted [timesApplied] times for [totalDeducted] in all. */
    data class Total(
        val promotionId: Long,
        val promotionName: String,
        val discountType: String,
        val timesApplied: Int,
        val totalDeducted: BigDecimal,
    )

    /** The totals of [rows], one per promotion group, ordered as described on [ZBonPromotionTotals]. */
    fun of(rows: List<ClosingPromotionRow>): List<Total> =
        rows
            .groupBy { Triple(it.promotionId, it.promotionName, it.discountType) }
            .map { (key, group) ->
                Total(
                    promotionId = key.first,
                    promotionName = key.second,
                    discountType = key.third,
                    timesApplied = group.size,
                    totalDeducted = group.fold(BigDecimal.ZERO) { sum, row -> sum + row.deductedAmount.toBigDecimal() },
                )
            }.sortedWith(compareBy<Total>({ it.promotionId }, { it.promotionName }, { it.discountType }))
}
