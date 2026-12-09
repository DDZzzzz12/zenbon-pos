package org.example.project.features.zBon.domain

import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.kassenbuch.ZBonBucket
import org.example.project.core.domain.enums.kassenbuch.zBonBucket
import java.math.BigDecimal

/**
 * The three sums a closing derives from its Kassenbuch entries: how a closing buckets its entries, the ONE definition,
 * used by the pre-transfer takings figure, the sweep's reported totals and the closing's forecast of its Eigenbelege.
 *
 * A Geldtransit is its own GV_TYP under DSFinV-K, NOT an Auszahlung, so it must not land in the reported [expenses]. It
 * still belongs in `closingBalance` (the cash genuinely left the drawer), which is why it gets its own bucket rather
 * than being skipped.
 */
data class ClosingKassenbuchBuckets(
    val expenses: BigDecimal,
    val revenues: BigDecimal,
    val transfers: BigDecimal,
) {
    companion object {
        /** The buckets of [entries] (each entry's type and stored total), summed in the given order. Pure. */
        fun of(entries: List<Pair<KassenbuchEntryType, BigDecimal>>): ClosingKassenbuchBuckets {
            var expenses = BigDecimal.ZERO
            var revenues = BigDecimal.ZERO
            var transfers = BigDecimal.ZERO
            entries.forEach { (entryType, amount) ->
                // Bucketed by the entry TYPE wherever DATEV has an opinion about it, falling back to the sign only for
                // the types it leaves unmapped. Splitting purely on the sign reported a CORRECTION_IN — the storno leg
                // of a correction to a cash expense, and so positive — as cash takings, while DATEV books that same
                // entry on the EXPENSE side. Measured on 2026-09-20, that inflated Z-Bon 139's cash_revenue to
                // 81,74 € against actual takings of 69,40 € (E2E-2026-09-20 #10).
                //
                // The partition stays total and every bucket still feeds closingBalance, so the closing arithmetic is
                // unchanged for every entry type — only the two REPORTED figures move, which is the whole point.
                when (entryType.zBonBucket(isNegative = amount < BigDecimal.ZERO)) {
                    ZBonBucket.REVENUE -> revenues += amount
                    ZBonBucket.EXPENSE -> expenses += amount
                    ZBonBucket.NEUTRAL -> transfers += amount
                }
            }
            return ClosingKassenbuchBuckets(expenses, revenues, transfers)
        }
    }
}
