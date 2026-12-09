package org.example.project.features.zBon.data.service

import org.example.project.features.order.domain.models.OrderItemRecord
import org.example.project.features.product.domain.models.ProductRecord
import org.example.project.utils.formatter.toPercentage
import org.example.project.utils.toBigDecimal
import java.math.BigDecimal

/**
 * Buckets Pfand components out of a pre-fetched list of billed order items, keyed by VAT rate
 * (spec 2026-07-09 §2.1). The caller passes items of the report's activeBills only — storno
 * consistency then follows by construction (activeBills excludes storno pairs).
 *
 * It needs the items' products ([ProductRecord.isDeposit], [ProductRecord.isDepositReturn]) by id and no
 * transaction.
 */
object ZBonPfandAggregator {
    /** Deposit (isDeposit, ≥ 0) and return (isDepositReturn, ≤ 0) totals for one VAT rate. */
    data class PfandTotals(
        val deposit: BigDecimal,
        val returned: BigDecimal,
    )

    /**
     * @param products the items' products by id; an item whose product is missing counts as neither deposit nor return.
     * @return map keyed by `vatRate.toPercentage()` ("19"/"7"/…); rates with no Pfand are absent.
     */
    fun aggregate(
        items: List<OrderItemRecord>,
        products: Map<Long, ProductRecord>,
    ): Map<String, PfandTotals> =
        aggregateLines(
            items.map { item ->
                val product = products[item.productId]
                PfandLine(
                    rate = item.vatRate.toBigDecimal().toPercentage(),
                    isDeposit = product?.isDeposit == true,
                    isDepositReturn = product?.isDepositReturn == true,
                    finalPrice = item.finalPrice.toBigDecimal(),
                )
            },
        )

    private fun aggregateLines(lines: List<PfandLine>): Map<String, PfandTotals> {
        val deposit = mutableMapOf<String, BigDecimal>()
        val returned = mutableMapOf<String, BigDecimal>()
        lines.forEach { line ->
            val rate = line.rate
            when {
                line.isDeposit -> deposit[rate] = (deposit[rate] ?: BigDecimal.ZERO) + line.finalPrice
                line.isDepositReturn -> returned[rate] = (returned[rate] ?: BigDecimal.ZERO) + line.finalPrice
            }
        }
        return (deposit.keys + returned.keys).associateWith { rate ->
            PfandTotals(deposit[rate] ?: BigDecimal.ZERO, returned[rate] ?: BigDecimal.ZERO)
        }
    }

    /** One billed item as the rule reads it, whatever form it was read in. */
    private data class PfandLine(
        val rate: String,
        val isDeposit: Boolean,
        val isDepositReturn: Boolean,
        val finalPrice: BigDecimal,
    )
}
