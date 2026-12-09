package org.example.project.features.zBon

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.features.zBon.domain.ClosingKassenbuchBuckets
import org.example.project.features.zBon.domain.ClosingLedgerSimulation
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals

/** [ClosingLedgerSimulation]: the closing's own Kassenbuch writes, simulated in memory for the forecast of its Eigenbelege. */
class ClosingLedgerSimulationTest {
    private val march = LocalDateTime.parse("2026-03-02T22:00")

    @Test
    fun `numbers continue each book's series and the target equal to the source gets both`() {
        val ledger =
            ClosingLedgerSimulation(
                march,
                mapOf(
                    FISCAL to ClosingLedgerSimulation.Book(listOf("2026-03-0001", "2026-03-0003", "2026-03-x"), BigDecimal("2.00")),
                    TRESOR to ClosingLedgerSimulation.Book(listOf("2026-03-0001"), BigDecimal("10.00")),
                ),
            )
        assertEquals("2026-03-0004", ledger.next(FISCAL), "one past the numeric maximum, a non-numeric tail ignored")
        // The top-up out of the Tresor, then into the fiscal book.
        assertEquals("2026-03-0002", ledger.next(TRESOR))
        assertEquals("2026-03-0005", ledger.next(FISCAL))
        // The Geldtransit into the Tresor, the top-up's own source: its number follows the top-up's.
        assertEquals("2026-03-0006", ledger.next(FISCAL))
        assertEquals("2026-03-0003", ledger.next(TRESOR))
    }

    @Test
    fun `a month prefix restarts at -0001`() {
        val april = LocalDateTime.parse("2026-04-01T00:00:01")
        val ledger = ClosingLedgerSimulation(april, mapOf(FISCAL to ClosingLedgerSimulation.Book(emptyList(), BigDecimal.ZERO)))
        assertEquals("2026-04-0001", ledger.next(FISCAL))
        assertEquals("2026-04-0002", ledger.next(FISCAL))
        assertEquals("2026-04", ClosingLedgerSimulation.prefixOf(april))
        assertEquals("01.04.2026", ClosingLedgerSimulation.belegDatumOf(april))
    }

    @Test
    fun `balances round-trip at column scale`() {
        val ledger = ClosingLedgerSimulation(march, mapOf(FISCAL to ClosingLedgerSimulation.Book(emptyList(), BigDecimal("2.0000"))))
        ledger.book(FISCAL, KassenbuchEntryType.CASH_SALE, BigDecimal("21.10"))
        ledger.book(FISCAL, KassenbuchEntryType.CASH_WITHDRAWAL, BigDecimal("-5.00"))
        // The repository writes `(opening + total).toDecimal()` and reads it back with `toBigDecimal()`: digit for digit.
        assertEquals(BigDecimal("18.1000"), ledger.balance(FISCAL))
        assertEquals(
            listOf(KassenbuchEntryType.CASH_SALE to BigDecimal("21.10"), KassenbuchEntryType.CASH_WITHDRAWAL to BigDecimal("-5.00")),
            ledger.entriesOf(FISCAL),
        )
        assertEquals(emptyList(), ledger.entriesOf(TRESOR))
    }

    @Test
    fun `bucketing equals ClosingKassenbuchBuckets for read and simulated entries alike`() {
        val read = listOf(KassenbuchEntryType.CASH_DEPOSIT to BigDecimal("3.00"), KassenbuchEntryType.CORRECTION_IN to BigDecimal("1.50"))
        val ledger = ClosingLedgerSimulation(march, mapOf(FISCAL to ClosingLedgerSimulation.Book(emptyList(), BigDecimal.ZERO)))
        ledger.book(FISCAL, KassenbuchEntryType.CASH_SALE, BigDecimal("21.10"))
        ledger.book(FISCAL, KassenbuchEntryType.CASH_TRANSFER_IN, BigDecimal("3.00"))
        ledger.book(FISCAL, KassenbuchEntryType.CASH_WITHDRAWAL, BigDecimal("-5.00"))
        ledger.book(FISCAL, KassenbuchEntryType.CASH_SURPLUS, BigDecimal("0.80"))

        val simulated = ledger.entriesOf(FISCAL)
        // The same entries as stored rows would carry them, bucketed by the one definition.
        assertEquals(
            ClosingKassenbuchBuckets.of(read + simulated),
            ClosingKassenbuchBuckets.of(
                read + simulated.map { (type, total) -> type to BigDecimal(total.toPlainString()) },
            ),
        )
        val buckets = ClosingKassenbuchBuckets.of(read + simulated)
        assertEquals(
            ClosingKassenbuchBuckets.of(read).revenues + ClosingKassenbuchBuckets.of(simulated).revenues,
            buckets.revenues,
            "the read and the simulated entries bucket independently and add up",
        )
        assertEquals(
            buckets.expenses + buckets.revenues + buckets.transfers,
            (read + simulated).fold(BigDecimal.ZERO) { sum, (_, amount) -> sum + amount },
            "the partition is total",
        )
    }

    private companion object {
        const val FISCAL = 1L
        const val TRESOR = 2L
    }
}
