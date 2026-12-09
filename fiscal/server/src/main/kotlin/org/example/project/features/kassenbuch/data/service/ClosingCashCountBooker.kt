package org.example.project.features.kassenbuch.data.service

import org.example.project.features.kassenbuch.domain.repository.CashBookRecordRepository
import org.example.project.features.kassenbuch.domain.repository.KassenbuchRecordRepository
import org.example.project.utils.formatter.formatGerman
import java.math.BigDecimal

/**
 * Books the drawer count of the "Z-Bon erstellen" dialog INSIDE the closing's own transaction (F58),
 * after the aggregate and the in-closing tip payouts, before the Geldtransit and the sweep.
 *
 * At that point the fiscal book's balance IS the drawer the operator counted: the book before the
 * closing, plus the day's cash takings (the aggregate), minus the tips just handed out. So the
 * Kassendifferenz can only ever assume payouts that are booked in the same transaction — and a
 * closing refused or failing anywhere rolls the difference back with everything else. The entry is
 * the standalone count's ([CashCountDifference]); a matching drawer books nothing.
 *
 * On records, inside the closing's write transaction: the balance through [records] (it sees the aggregate, the
 * top-up and the payouts written earlier in the closing), the number through [writer], the entry and its link
 * through [InClosingEntryWriter]. The Eigenbeleg was rendered before the closing's transaction, from the closing's
 * forecast (lead ruling 6, (A″)); the count takes its document from the [InClosingEigenbelege] port.
 */
internal class ClosingCashCountBooker(
    private val writer: KassenbuchEntryWriter,
    private val links: KassenbuchDocumentLinks,
    private val books: CashBookRecordRepository,
    private val records: KassenbuchRecordRepository,
) {
    /** The difference entry, PENDING until phase 2 signs it. */
    data class Booked(
        val headerId: Long,
        val belegNr: String,
        val difference: BigDecimal,
        val processType: String,
        val processData: String,
    )

    /**
     * What the closing hands over: [takings] = the aggregate's netCashAmount, [tipPayouts] = Σ in-closing
     * CASH payouts, [topUp] = the top-up put in from another book before them (F59), zero without one.
     */
    data class Count(
        val counted: BigDecimal,
        val takings: BigDecimal,
        val tipPayouts: BigDecimal,
        val topUp: BigDecimal = BigDecimal.ZERO,
    )

    /** Requires the closing's ambient transaction; returns null for a matching drawer. */
    fun book(
        count: Count,
        closing: ClosingTipPayoutBooker.Closing,
        eigenbelege: InClosingEigenbelege,
    ): Booked? {
        val expected = records.currentBalance(closing.shopId, closing.fiscalBookId)
        val difference = count.counted - expected
        if (difference.signum() == 0) return null

        val description = descriptionOf(count, expected, closing.belegDatum)
        val belegNr = writer.nextBelegNr(closing.fiscalBookId, closing.at)
        val eigenbeleg =
            CashCountDifference
                .eigenbeleg(
                    belegNr = belegNr,
                    belegDatum = closing.belegDatum,
                    difference = difference,
                    description = description,
                    operatorId = closing.operatorId,
                ).let(eigenbelege::documentFor)
        val request =
            CashCountDifference
                .request(difference, closing.belegDatum, description, eigenbeleg)
                .copy(cashBookId = closing.fiscalBookId)
        val written = InClosingEntryWriter.write(writer, links, books, closing.shopId, closing.operatorId, request, belegNr)
        return Booked(
            headerId = written.header.id,
            belegNr = belegNr,
            difference = difference,
            processType = written.payload.processType,
            processData = written.payload.processData,
        )
    }

    companion object {
        /**
         * The count's Eigenbeleg description (and, cut to 120, its `nachricht`) for a drawer the book [expected] to hold:
         * one spelling for the booker and the forecast.
         */
        fun descriptionOf(
            count: Count,
            expected: BigDecimal,
            belegDatum: String,
        ): String {
            val bookBefore = expected - count.takings - count.topUp + count.tipPayouts
            return "Kassenzählung zum $belegDatum: gezählt ${formatGerman(count.counted)} EUR, " +
                "Soll ${formatGerman(expected)} EUR (Buch ${formatGerman(bookBefore)} + " +
                "Bareinnahmen ${formatGerman(count.takings)}" +
                (if (count.topUp.signum() > 0) " + Einlage ${formatGerman(count.topUp)}" else "") +
                (if (count.tipPayouts.signum() > 0) " - Trinkgeld-Auszahlung ${formatGerman(count.tipPayouts)}" else "") +
                ")"
        }
    }
}
