package org.example.project.features.zBon

import org.example.project.features.bill.domain.models.ClosingPromotionRow
import org.example.project.features.zBon.domain.ZBonPromotionTotals
import org.example.project.features.zBon.domain.ZBonPromotionTotals.Total
import org.example.project.money.Decimal
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals

/** [ZBonPromotionTotals]: the closing's per-promotion count and total, reduced in Kotlin with [BigDecimal]. */
class ZBonPromotionTotalsTest {
    private fun row(
        id: Long,
        promotion: Long,
        amount: String,
        name: String = "Promotion $promotion",
        type: String = "PERCENTAGE",
    ) = ClosingPromotionRow(id, promotion, name, type, Decimal.parse(amount))

    @Test
    fun `two rows of one promotion sum exactly`() {
        val totals = ZBonPromotionTotals.of(listOf(row(1, 7, "0.1000"), row(2, 7, "0.2000")))

        assertEquals(listOf(Total(7, "Promotion 7", "PERCENTAGE", 2, BigDecimal("0.3000"))), totals)
        assertEquals("0.3000", totals.single().totalDeducted.toPlainString(), "column scale kept, no binary rounding")
    }

    @Test
    fun `groups ordered by promotion id`() {
        val totals =
            ZBonPromotionTotals.of(
                listOf(
                    row(1, 9, "1.0000", type = "FIXED_AMOUNT"),
                    row(2, 3, "0.0001"),
                    row(3, 9, "2.5000", type = "FIXED_AMOUNT"),
                    row(4, 5, "4.4444", type = "FREE_ITEM"),
                    row(5, 3, "0.0002"),
                    // Same promotion id, another name: base's GROUP BY keeps it a group of its own.
                    row(6, 5, "1.0000", name = "Renamed", type = "FREE_ITEM"),
                ),
            )

        assertEquals(
            listOf(
                Total(3, "Promotion 3", "PERCENTAGE", 2, BigDecimal("0.0003")),
                Total(5, "Promotion 5", "FREE_ITEM", 1, BigDecimal("4.4444")),
                Total(5, "Renamed", "FREE_ITEM", 1, BigDecimal("1.0000")),
                Total(9, "Promotion 9", "FIXED_AMOUNT", 2, BigDecimal("3.5000")),
            ),
            totals,
        )
    }

    @Test
    fun `empty in, empty out`() {
        assertEquals(emptyList(), ZBonPromotionTotals.of(emptyList()))
    }
}
