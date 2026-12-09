package org.example.project.features.kassenbuch.data.service

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import org.example.project.features.kassenbuch.domain.KassenbuchBelegNumbers
import org.example.project.features.kassenbuch.domain.models.KassenbuchHeaderRecord
import org.example.project.features.kassenbuch.domain.models.NewKassenbuchEntry
import org.example.project.features.kassenbuch.domain.models.NewKassenbuchLine
import org.example.project.features.kassenbuch.domain.repository.CashBookRecordRepository
import org.example.project.features.kassenbuch.domain.repository.KassenbuchRecordRepository
import org.example.project.features.payment.domain.repository.PaymentTypeRepository
import org.slf4j.LoggerFactory

/**
 * The one Kassenbuch row writer and the one Beleg-Nr source: every entry (the signed entry, corrections, transfers,
 * the cash-book close, the Z-Bon aggregate and the in-closing writers) is written by [create], and every number comes
 * from [nextBelegNr]. Non-suspend; every call runs on the caller's transaction and takes no lock (the caller holds
 * `FiscalLocks.CASH_LEDGER`, which is what keeps a book's numbers and balances in sequence).
 *
 * [create] keeps the entity writer's rules: a `belegDatum` that is not `DD.MM.YYYY` is refused before anything is read;
 * a null book is the shop's fiscal book; an unknown book is an [IllegalStateException]; an unknown counterparty book,
 * corrected entry or payment type is stored NULL (the payment type with a WARN, because the export then falls back to
 * the legacy accounts). The balance chains off the book's newest entry whatever shop booked it, and `created_at` is
 * [now].
 */
class KassenbuchEntryWriter(
    private val records: KassenbuchRecordRepository,
    private val books: CashBookRecordRepository,
    private val paymentTypes: PaymentTypeRepository,
    private val now: () -> LocalDateTime,
) {
    private val logger = LoggerFactory.getLogger(KassenbuchEntryWriter::class.java)

    /** Writes [entry] with its lines and returns the header as stored. */
    fun create(entry: NewKassenbuchEntry): KassenbuchHeaderRecord {
        logger.info(
            "Creating kassenbuch header for shop: ${entry.shopId}, employee: ${entry.employeeId}, lineItems: ${entry.lines.size}",
        )
        require(isValidDdMmYyyy(entry.belegDatum)) { "Invalid belegDatum format, valid format: DD.MM.YYYY" }

        val cashBookId =
            entry.cashBookId?.let { id -> (books.findById(id) ?: error("Cash book $id not found")).id }
                ?: books.fiscalBookFor(entry.shopId).id
        val openingBalance = records.lastBalanceInBook(cashBookId)
        val stored =
            entry.copy(
                counterpartyBookId = entry.counterpartyBookId?.takeIf { books.findById(it) != null },
                correctsHeaderId = entry.correctsHeaderId?.takeIf { records.headerExists(it) },
                lines = withKnownPaymentTypes(entry.lines),
            )
        val id = records.insertEntry(stored, cashBookId, openingBalance, now())

        logger.info("Successfully created kassenbuch header with ID: $id, ${entry.lines.size} line items")
        return checkNotNull(records.findHeader(id)) { "Kassenbuch header $id not readable right after its insert" }
    }

    /** The next number of book [cashBookId]'s series in [now]'s month (see [KassenbuchBelegNumbers]). */
    fun nextBelegNr(cashBookId: Long): String = nextBelegNr(cashBookId, now())

    /**
     * The next number of book [cashBookId]'s series in [at]'s month: for a writer that books several entries at one
     * instant it read once (the Z-Bon closing, whose Eigenbelege were forecast and rendered for that instant).
     */
    fun nextBelegNr(
        cashBookId: Long,
        at: LocalDateTime,
    ): String = KassenbuchBelegNumbers.next(records.belegNrsInSeries(cashBookId, KassenbuchBelegNumbers.prefix(at)), at)

    /** [lines] with every payment type no row carries cleared; one read, and only when a line names a type. */
    private fun withKnownPaymentTypes(lines: List<NewKassenbuchLine>): List<NewKassenbuchLine> {
        if (lines.none { it.paymentTypeId != null }) return lines
        val known = paymentTypes.getAllPaymentTypes(includeInactive = true).map { it.id }.toSet()
        return lines.map { line ->
            val id = line.paymentTypeId
            if (id == null || id in known) return@map line
            // Null is the designed degradation: the export resolver treats a null paymentTypeId as whole-line legacy
            // account fallback.
            logger.warn("Payment type $id not found for kassenbuch line — line will resolve to legacy accounts at export")
            line.copy(paymentTypeId = null)
        }
    }

    private fun isValidDdMmYyyy(input: String): Boolean {
        if (input.length != 10) return false
        if (input[2] != '.' || input[5] != '.') return false

        val day = input.substring(0, 2).toIntOrNull() ?: return false
        val month = input.substring(3, 5).toIntOrNull() ?: return false
        val year = input.substring(6, 10).toIntOrNull() ?: return false

        return try {
            LocalDate(year, month, day)
            true
        } catch (e: IllegalArgumentException) {
            false
        }
    }
}
