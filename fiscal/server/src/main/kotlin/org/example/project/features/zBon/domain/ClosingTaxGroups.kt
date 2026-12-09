package org.example.project.features.zBon.domain

import org.example.project.features.bill.domain.models.BillRecord
import org.example.project.features.bill.domain.models.BillVatDetailRecord
import org.example.project.utils.toBigDecimal
import java.math.BigDecimal

/**
 * A closing's tax groups: its active bills' VAT details summed per VAT id, in first-encounter order over the id-ordered
 * bills, which is the order the closing inserts them in (and so the id order the aggregate reads them back in). Pure.
 */
object ClosingTaxGroups {
    /** One tax group: the VAT id and its three sums. */
    data class Group(
        val vatId: String,
        val netAmount: BigDecimal,
        val vatAmount: BigDecimal,
        val grossAmount: BigDecimal,
    )

    fun of(
        activeBills: List<BillRecord>,
        vatDetailsByBill: Map<Long, List<BillVatDetailRecord>>,
    ): List<Group> =
        activeBills
            .flatMap { vatDetailsByBill[it.id].orEmpty() }
            .groupBy { it.vatId }
            .map { (vatId, details) ->
                Group(
                    vatId = vatId,
                    netAmount = details.sumOf { it.netAmount.toBigDecimal() },
                    vatAmount = details.sumOf { it.vatAmount.toBigDecimal() },
                    grossAmount = details.sumOf { it.totalAmount.toBigDecimal() },
                )
            }
}
