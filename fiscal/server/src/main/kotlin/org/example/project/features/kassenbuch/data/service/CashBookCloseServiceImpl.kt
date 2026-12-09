/**
 * Implementation of [CashBookCloseService].
 *
 * Throws [PosException] on errors; the global StatusPages handler converts to
 * application/problem+json. [preview] is read-only — no `cash_book_close` row is written, nothing
 * is locked. [close] is where the Kassensturz actually happens: it reuses [buildPreview] (so a
 * book that cannot be previewed cannot be closed either), books the counted/book difference as a
 * real accounting entry, and locks the period.
 *
 * [preview] and [closeHistory] read records in one [Transactor.run]. [close] books through [PrerenderedEigenbelege]
 * (fiscal slice 4, lead ruling 1): a read-only pre-check runs the guards and builds the difference entry's Eigenbeleg,
 * the PDF is rendered outside any transaction, and the locked transaction (first statement `FiscalLocks.CASH_LEDGER`)
 * re-runs the guards, re-derives the close and, when it still matches what was rendered, records the document, books
 * the difference entry, locks the period and writes the close row together. A count that matches the book renders
 * nothing and books no entry.
 */
package org.example.project.features.kassenbuch.data.service

import io.ktor.http.HttpStatusCode
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlinx.datetime.atTime
import kotlinx.datetime.isoDayNumber
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import org.example.project.core.domain.dto.kassenbuch.CashBookDto
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.enums.kassenbuch.CashBookCloseInterval
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.core.error.PosErrorCode
import org.example.project.db.DatabaseEngine
import org.example.project.db.Transactor
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.kassenbuch.domain.KassenbuchEntryDrafts
import org.example.project.features.kassenbuch.domain.models.CashBookCloseRecord
import org.example.project.features.kassenbuch.domain.models.CashBookRecord
import org.example.project.features.kassenbuch.domain.models.EigenbelegContent
import org.example.project.features.kassenbuch.domain.models.NewCashBookClose
import org.example.project.features.kassenbuch.domain.repository.CashBookCloseRepository
import org.example.project.features.kassenbuch.domain.repository.CashBookRecordRepository
import org.example.project.features.kassenbuch.domain.repository.KassenbuchRecordRepository
import org.example.project.features.kassenbuch.domain.service.CashBookCloseService
import org.example.project.features.kassenbuch.domain.service.KassenbuchDocuments
import org.example.project.infrastructure.errors.PosException
import org.example.project.utils.formatter.currentTimeStamp
import org.example.project.utils.formatter.formatGerman
import org.example.project.utils.formatter.toDecimalString
import java.math.BigDecimal
import java.util.UUID

class CashBookCloseServiceImpl(
    private val books: CashBookRecordRepository,
    private val closes: CashBookCloseRepository,
    private val kassenbuch: KassenbuchRecordRepository,
    /** The one Kassenbuch row writer and Beleg-Nr source. */
    private val writer: KassenbuchEntryWriter,
    private val links: KassenbuchDocumentLinks,
    private val employees: EmployeeRepository,
    private val documents: KassenbuchDocuments,
    private val engine: DatabaseEngine,
    private val tx: Transactor,
) : CashBookCloseService {
    private val prerendered = PrerenderedEigenbelege(documents, tx, engine)

    override suspend fun preview(cashBookId: Long): CashBookDto.ClosePreviewDto =
        tx.run {
            val data = buildPreview(cashBookId)
            CashBookDto.ClosePreviewDto(
                cashBookId = data.book.id,
                cashBookName = data.book.name,
                periodStart = data.periodStart.toString(),
                periodEnd = data.periodEnd.toString(),
                bookBalance = data.bookBalance.toDecimalString(),
            )
        }

    override suspend fun close(
        employeeId: String,
        cashBookId: Long,
        countedBalance: BigDecimal,
        notes: String?,
    ): CashBookDto.CloseResponseDto =
        // Round-8 R7-D9, the SAME lock and the SAME reason as CashBookTransferServiceImpl.createTransfer /
        // KassenbuchServiceImpl.createSignedEntry: this path creates a Kassenbuch entry, so it must serialize against
        // ZBonServiceImpl.createReport, which holds FiscalLocks.CASH_LEDGER for its whole closing transaction. Without
        // it the difference entry could commit invisibly INSIDE the closing's REPEATABLE_READ snapshot and be stranded
        // is_locked=false — and there is no unlock/delete/repair path for a stranded entry. PrerenderedEigenbelege
        // takes the lock as the first statement of the locked transaction; the close that binds is the one re-derived
        // under it.
        prerendered
            .book(
                plan = { planClose(cashBookId, countedBalance, employeeId) },
                contentsOf = { listOfNotNull(it.content) },
                bookNamesOf = { listOf(it.preview.book.name) },
                bindingOf = { it.binding },
                write = { plan, documentIds -> writeClose(plan, documentIds, notes) },
            ).toResponseDto()

    override suspend fun closeHistory(cashBookId: Long): List<CashBookDto.CloseResponseDto> =
        tx.run {
            books.findById(cashBookId) ?: throw bookNotFound(cashBookId)
            closes.historyOf(cashBookId).map { it.toResponseDto() }
        }

    /** What [preview] and [close] share: the derived period plus the guards that gate both. */
    private data class PreviewData(
        val book: CashBookRecord,
        val periodStart: LocalDate,
        val periodEnd: LocalDate,
        val bookBalance: BigDecimal,
    )

    /**
     * A Kassensturz as the guards and the book give it, before anything is written: the preview, the count and its
     * difference, the employee, and — when the count differs — the difference entry's number and its Eigenbeleg.
     */
    private data class ClosePlan(
        val preview: PreviewData,
        val countedBalance: BigDecimal,
        val difference: BigDecimal,
        val employeeId: UUID,
        val belegNr: String?,
    ) {
        val entryType: KassenbuchEntryType
            get() = if (difference.signum() > 0) KassenbuchEntryType.CASH_SURPLUS else KassenbuchEntryType.CASH_SHORTAGE

        val belegDatum: String get() = formatBelegDatum(preview.periodEnd)

        /** Everything the close row takes from the book: a booking or a close in between changes it. */
        val binding: List<Any> get() = listOf(preview.periodStart, preview.periodEnd, preview.bookBalance, difference)

        /** The difference entry's Eigenbeleg; null when the count matches the book. */
        val content: EigenbelegContent?
            get() {
                val number = belegNr ?: return null
                val amountLabel =
                    if (difference.signum() > 0) "+${formatGerman(difference)} EUR" else "-${formatGerman(difference.abs())} EUR"
                return EigenbelegContent(
                    belegNr = number,
                    date = belegDatum,
                    entryType = entryType.displayName,
                    amount = amountLabel,
                    description =
                        "Kassensturz ${preview.book.name} zum $belegDatum: gezählt ${formatGerman(countedBalance)} EUR, " +
                            "Buch ${formatGerman(preview.bookBalance)} EUR",
                    employeeId = employeeId,
                )
            }
    }

    /** The guards of a close, in their order, and what it books; caller's transaction, writes nothing. */
    private fun planClose(
        cashBookId: Long,
        countedBalance: BigDecimal,
        employeeId: String,
    ): ClosePlan {
        val data = buildPreview(cashBookId)
        val difference = countedBalance - data.bookBalance
        val employeeUuid = UUID.fromString(employeeId)
        employees.getEmployeeById(employeeUuid) ?: throw employeeNotFound(employeeId)
        // A Kassensturz that never books the delta is bookkeeping theatre: the book would
        // stay knowingly wrong and the discrepancy would compound into the next period.
        val belegNr = if (difference.signum() != 0) writer.nextBelegNr(data.book.id) else null
        return ClosePlan(data, countedBalance, difference, employeeUuid, belegNr)
    }

    /**
     * The close's writes, under the lock: the difference entry linked to its Eigenbeleg (if any), the period lock and
     * the close row. Non-suspend, caller's transaction.
     */
    private fun writeClose(
        plan: ClosePlan,
        documentIds: List<Long>,
        notes: String?,
    ): CashBookCloseRecord {
        val book = plan.preview.book
        val differenceHeaderId = plan.belegNr?.let { belegNr -> createDifferenceEntry(plan, belegNr, documentIds.single()) }

        lockPeriod(book.id, plan.preview.periodEnd, differenceHeaderId)

        return closes.create(
            NewCashBookClose(
                cashBookId = book.id,
                periodStart = plan.preview.periodStart,
                periodEnd = plan.preview.periodEnd,
                bookBalance = plan.preview.bookBalance,
                countedBalance = plan.countedBalance,
                difference = plan.difference,
                differenceHeaderId = differenceHeaderId,
                closedBy = plan.employeeId,
                closedAt = currentTimeStamp(),
                notes = notes,
            ),
        )
    }

    private fun buildPreview(cashBookId: Long): PreviewData {
        val book = books.findById(cashBookId) ?: throw bookNotFound(cashBookId)
        requireNonFiscal(book)

        val derivedStart = derivePeriodStart(book) ?: throw nothingToClose(book)
        val today = currentTimeStamp().date
        val periodEnd = computePeriodEnd(book.closeInterval, derivedStart).coerceAtMost(today)

        // derivedStart is the day AFTER the previous close, while periodEnd is capped at today —
        // so closing twice without a day passing derives start = tomorrow, end = today.
        // Left unguarded that writes an inverted-period row, re-locks the whole book, and books a
        // SECOND difference entry: a Kassensturz the operator can repeat at will, each one moving
        // the balance again. Periods must also stay ordered, and this is what enforces it, since
        // the caller never supplies a period to put out of order.
        //
        // But a repeat is refused only when there is genuinely nothing new (T9-11). Entries booked
        // AFTER today's close are unlocked, block a Stammdaten edit (OpenBusinessCheck, ALL_BOOKS)
        // and can only be locked by a Kassensturz of this book — refusing it until tomorrow left the
        // operator with no way out for the rest of the day. So when unlocked entries exist, a
        // same-day follow-up close covers today again (periodStart = periodEnd = today): still
        // ordered and gapless, and it sweeps exactly the entries booked since the previous close.
        val periodStart =
            when {
                periodEnd >= derivedStart -> derivedStart
                kassenbuch.hasUnlockedEntriesInBook(book.id) -> today
                else ->
                    throw PosException(
                        PosErrorCode.VALIDATION_FAILED,
                        HttpStatusCode.UnprocessableEntity,
                        "Cash book '${book.name}' has nothing new to close: the last close already covers " +
                            "everything through ${derivedStart.minus(1, DateTimeUnit.DAY)}",
                    )
            }

        val balance = kassenbuch.currentBalance(book.shopId, cashBookId)

        return PreviewData(book, periodStart, periodEnd, balance)
    }

    private fun requireNonFiscal(book: CashBookRecord) {
        if (book.isFiscal) {
            throw PosException(
                PosErrorCode.VALIDATION_FAILED,
                HttpStatusCode.UnprocessableEntity,
                "'${book.name}' is the fiscal Ladenkasse — it is closed by the Z-Bon, not a Kassensturz",
            )
        }
    }

    /**
     * The day after the previous close's `periodEnd`, or the date of the book's earliest entry
     * when it has never been closed. Null when there is neither — nothing to close yet.
     */
    private fun derivePeriodStart(book: CashBookRecord): LocalDate? {
        val previousClose = closes.latestFor(book.id)
        if (previousClose != null) {
            return previousClose.periodEnd.plus(1, DateTimeUnit.DAY)
        }

        // createdAt, not belegDatum — the latter is an operator-typed varchar that neither sorts
        // nor parses reliably (see KassenbuchEntryFilter).
        return kassenbuch.earliestCreatedAtInBook(book.id)?.date
    }

    private fun computePeriodEnd(
        interval: CashBookCloseInterval,
        periodStart: LocalDate,
    ): LocalDate =
        when (interval) {
            CashBookCloseInterval.WEEKLY -> endOfIsoWeek(periodStart)
            CashBookCloseInterval.MONTHLY -> endOfMonth(periodStart)
            CashBookCloseInterval.QUARTERLY -> endOfQuarter(periodStart)
            CashBookCloseInterval.MANUAL -> currentTimeStamp().date
        }

    private fun endOfIsoWeek(date: LocalDate): LocalDate {
        val daysUntilSunday = DayOfWeek.SUNDAY.isoDayNumber - date.dayOfWeek.isoDayNumber
        return date.plus(daysUntilSunday, DateTimeUnit.DAY)
    }

    private fun endOfMonth(date: LocalDate): LocalDate =
        LocalDate(date.year, date.monthNumber, 1)
            .plus(1, DateTimeUnit.MONTH)
            .plus(-1, DateTimeUnit.DAY)

    private fun endOfQuarter(date: LocalDate): LocalDate {
        val quarterStartMonth = ((date.monthNumber - 1) / 3) * 3 + 1
        return LocalDate(date.year, quarterStartMonth, 1)
            .plus(3, DateTimeUnit.MONTH)
            .plus(-1, DateTimeUnit.DAY)
    }

    /**
     * Books the counted/book difference as one CASH_SURPLUS (positive) or CASH_SHORTAGE (negative) entry, dated the
     * period's end, numbered [belegNr] from the book's own series, linked to its mandatory Eigenbeleg [documentId].
     * Returns the entry's id.
     */
    private fun createDifferenceEntry(
        plan: ClosePlan,
        belegNr: String,
        documentId: Long,
    ): Long {
        val book = plan.preview.book
        val signedAmount = plan.difference.toPlainString()
        // A non-fiscal book (guaranteed by requireNonFiscal, above) is not an elektronisches
        // Aufzeichnungssystem — §146a does not reach it, so this entry is never signed: NOT_APPLICABLE from the insert.
        val header =
            writer.create(
                KassenbuchEntryDrafts.of(
                    shopId = book.shopId,
                    employeeId = plan.employeeId,
                    header =
                        KassenbuchDto.KassenbuchData(
                            entryType = plan.entryType,
                            belegNr = belegNr,
                            vorzBetrag = signedAmount,
                            belegDatum = plan.belegDatum,
                            belegtext = KassensturzBelegtext.of(book.name, plan.entryType),
                            cashBookId = book.id,
                        ),
                    lines = listOf(KassenbuchDto.LineItemData(vorzBetrag = signedAmount, ustSatz = null)),
                    status = TseSigningStatus.NOT_APPLICABLE,
                ),
            )
        links.link(header.id, documentId)
        return header.id
    }

    /**
     * Locks every unlocked entry in [bookId] up to [periodEnd] — the difference entry included,
     * even though its `createdAt` is NOW and so may fall AFTER `periodEnd` when the period being
     * closed ended in the past. Excluding it there would strand it `isLocked = false` forever: a
     * later close would exclude it again for the same reason, and there is no repair path (see
     * `KassenbuchHeaderTable.isLocked`'s KDoc).
     *
     * Scoped to the book ONLY, never by date/shop alone — the second-writer invariant in that same
     * KDoc requires this predicate be structurally incapable of touching the fiscal book's rows (the
     * Z-Bon sweep's) or another non-fiscal book's rows ([KassenbuchRecordRepository.lockUnlockedInBook]).
     */
    private fun lockPeriod(
        bookId: Long,
        periodEnd: LocalDate,
        differenceHeaderId: Long?,
    ) {
        kassenbuch.lockUnlockedInBook(bookId, periodEnd.plus(1, DateTimeUnit.DAY).atTime(0, 0, 0), differenceHeaderId)
    }

    private fun CashBookCloseRecord.toResponseDto(): CashBookDto.CloseResponseDto =
        CashBookDto.CloseResponseDto(
            cashBookId = cashBookId,
            periodStart = periodStart.toString(),
            periodEnd = periodEnd.toString(),
            bookBalance = bookBalance.toDecimalString(),
            countedBalance = countedBalance.toDecimalString(),
            difference = difference.toDecimalString(),
            differenceHeaderId = differenceHeaderId,
            closedByEmployeeId = closedBy.toString(),
            closedAt = closedAt.toString(),
            notes = notes,
        )

    private fun bookNotFound(id: Long) = PosException(PosErrorCode.RESOURCE_NOT_FOUND, HttpStatusCode.NotFound, "Cash book with id=$id not found")

    private fun nothingToClose(book: CashBookRecord) =
        PosException(
            PosErrorCode.VALIDATION_FAILED,
            HttpStatusCode.UnprocessableEntity,
            "Cash book '${book.name}' has no entries and has never been closed — nothing to close",
        )

    private fun employeeNotFound(employeeId: String) = PosException(PosErrorCode.EMPLOYEE_NOT_FOUND, HttpStatusCode.NotFound, "Employee not found: $employeeId")

    private companion object {
        @Suppress("DefaultLocale")
        fun formatBelegDatum(date: LocalDate): String = String.format("%02d.%02d.%04d", date.dayOfMonth, date.monthNumber, date.year)
    }
}
