package org.example.project.testutils.seed.races

import org.example.project.core.domain.dto.kassenbuch.CashBookDto
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.dto.report.ZBonDto
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.zBon.TipPayoutMethod
import org.example.project.core.error.PosErrorCode
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.bool
import org.example.project.testutils.seed.closing.ClosingDocuments
import org.example.project.testutils.seed.decimal
import org.example.project.testutils.seed.long
import org.example.project.utils.formatter.currentTimeStamp
import java.io.File
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What the Kassenbuch and Z-Bon race cases share (step 5 S4o): the requests they send, the rows they read from the
 * case's database and the invariants they assert (one Beleg-Nr series per book, chained balances, a Tresor close that
 * equals the entries it locked). Reads are plain SQL on committed state ([TestDbScope.sql]); a receipt is a file under
 * [docRoot] plus its `documents` row, as an upload leaves it. Never call these from inside a transactor block.
 */
class CashLedgerCase(
    private val db: TestDbScope,
    private val docRoot: () -> File,
    private val tag: String,
) {
    private var receipts = 0

    fun reset() {
        receipts = 0
    }

    // ── requests ───────────────────────────────────────────────────────────────────────────────

    fun deposit(
        amount: String,
        documentId: Long? = receipt(),
        text: String = "Wechselgeld",
    ) = KassenbuchDto.CreateKassenbuchEntryRequestDto(
        entryType = KassenbuchEntryType.CASH_DEPOSIT,
        lines = listOf(KassenbuchDto.EntryLineDto(vatRate = "0", amount = amount)),
        belegtext = text,
        documentId = documentId,
    )

    fun expense(
        amount: String,
        cashBookId: Long,
        belegtext: String,
    ) = KassenbuchDto.CreateKassenbuchEntryRequestDto(
        entryType = KassenbuchEntryType.CASH_EXPENSE,
        lines = listOf(KassenbuchDto.EntryLineDto(vatRate = "19", amount = amount)),
        belegtext = belegtext,
        documentId = receipt(),
        cashBookId = cashBookId,
    )

    fun withdrawal(amount: BigDecimal) =
        KassenbuchDto.CreateKassenbuchEntryRequestDto(
            entryType = KassenbuchEntryType.CASH_WITHDRAWAL,
            lines = listOf(KassenbuchDto.EntryLineDto(vatRate = "0", amount = amount.toPlainString())),
            belegtext = "Bankeinzahlung",
            documentId = receipt(),
        )

    fun transfer(
        from: Long,
        to: Long,
        amount: BigDecimal,
    ) = CashBookDto.CreateTransferRequestDto(from, to, amount.toPlainString(), today(), note = "Abschöpfung")

    fun tipPayout(
        employeeId: UUID,
        amount: String,
        method: TipPayoutMethod,
    ) = ZBonDto.CreateTipPayoutRequestDto(employeeId = employeeId.toString(), amount = amount, method = method)

    /** A receipt as an upload leaves it: a file under the document root plus its row; the row's id. */
    fun receipt(): Long {
        receipts += 1
        val name = "receipt-$receipts.pdf"
        val bytes = "%PDF-1.4 $name".toByteArray()
        File(docRoot(), "receipts/$name").apply {
            parentFile.mkdirs()
            writeBytes(bytes)
        }
        return ClosingDocuments(db.seed)
            .create(
                filename = name,
                fileType = "RECEIPT",
                filePath = "receipts/$name",
                fileSize = bytes.size.toLong(),
                uploadedAt = currentTimeStamp(),
                uploadedBy = UUID.fromString(admin()),
                contentHash = "$tag-$name-${UUID.randomUUID()}",
            ).id
    }

    @Suppress("DEPRECATION")
    fun today(): String = currentTimeStamp().date.let { "%02d.%02d.%04d".format(it.dayOfMonth, it.monthNumber, it.year) }

    // ── reads ──────────────────────────────────────────────────────────────────────────────────

    data class Row(
        val id: Long,
        val belegNr: String,
        val total: BigDecimal,
        val balance: BigDecimal,
        val locked: Boolean,
        val zBonId: Long?,
    )

    data class CloseRow(
        val bookBalance: BigDecimal,
        val countedBalance: BigDecimal,
        val difference: BigDecimal,
        val differenceHeaderId: Long?,
    )

    data class Counts(
        val headers: Int,
        val payouts: Int,
        val closes: Int,
    ) {
        operator fun minus(other: Counts) = Counts(headers - other.headers, payouts - other.payouts, closes - other.closes)
    }

    fun count(table: String): Int = db.sql.long("SELECT COUNT(*) FROM $table").toInt()

    fun counts(): Counts = Counts(count("kassenbuch_header"), count("employee_tip_payout"), count("cash_book_close"))

    fun zBonCount(): Int = count("zbon")

    private fun rowOf(map: Map<String, Any?>) =
        Row(
            (map.getValue("id") as Number).toLong(),
            map.getValue("beleg_nr") as String,
            map.decimal("total_amount"),
            map.decimal("current_balance"),
            map.bool("is_locked"),
            (map["zbon_id"] as Number?)?.toLong(),
        )

    private val rowColumns = "id, beleg_nr, total_amount, current_balance, is_locked, zbon_id"

    /** Book [cashBookId]'s entries in id order. */
    fun rowsOf(cashBookId: Long): List<Row> =
        db.sql.rows("SELECT $rowColumns FROM kassenbuch_header WHERE cash_book_id = ? ORDER BY id", cashBookId).map(::rowOf)

    /** The one entry whose text is [text]. */
    fun rowWithText(text: String): Row =
        db.sql
            .rows("SELECT $rowColumns FROM kassenbuch_header WHERE belegtext = ?", text)
            .map(::rowOf)
            .single()

    fun admin(): String = db.sql.string("SELECT employee_id FROM employees WHERE username = 'admin'")!!

    fun ladenkasse(): Long = db.sql.long("SELECT id FROM cash_book WHERE is_fiscal = TRUE")

    // ── invariants ─────────────────────────────────────────────────────────────────────────────

    /**
     * The Tresor's single close: its `book_balance` is the sum of every entry it locked except its own difference
     * entry (the book was never closed before), `counted = book_balance + difference`, and only an entry booked after
     * the close is unlocked.
     */
    fun assertCloseMatchesLockedEntries(
        tresorId: Long,
        counted: BigDecimal,
    ) {
        val close =
            db.sql
                .rows(
                    "SELECT book_balance, counted_balance, difference, difference_header_id FROM cash_book_close WHERE cash_book_id = ?",
                    tresorId,
                ).single()
                .let {
                    CloseRow(
                        it.decimal("book_balance"),
                        it.decimal("counted_balance"),
                        it.decimal("difference"),
                        (it["difference_header_id"] as Number?)?.toLong(),
                    )
                }
        val differenceHeaderId = assertNotNull(close.differenceHeaderId, "a count one below the book books a difference entry: $close")
        val rows = rowsOf(tresorId)
        val lockedSum = rows.filter { it.locked && it.id != differenceHeaderId }.fold(BigDecimal.ZERO) { sum, row -> sum + row.total }
        assertDecimal(lockedSum, close.bookBalance, "book_balance is the balance of the entries the close locked: $rows")
        assertDecimal(close.bookBalance + close.difference, close.countedBalance, "counted = book + difference")
        assertDecimal(counted, close.countedBalance, "the count as given")
        assertSeriesAndChain(rows, rows.size)
        rows.filter { !it.locked }.forEach { assertTrue(it.id > differenceHeaderId, "only an entry booked after the close is unlocked: $rows") }
    }

    /**
     * [rows] (one book, id order, all booked this month) hold [expected] entries whose Beleg numbers are one series
     * counting 1, 2, 3, … without a gap or repeat, and whose balances chain from zero.
     */
    fun assertSeriesAndChain(
        rows: List<Row>,
        expected: Int,
    ) {
        assertEquals(expected, rows.size, "entries in the book: $rows")
        assertEquals(1, rows.map { it.belegNr.substringBeforeLast('-') }.distinct().size, "one series: $rows")
        assertEquals((1..rows.size).toList(), rows.map { it.belegNr.substringAfterLast('-').toInt() }, "consecutive, distinct: $rows")
        rows.fold(BigDecimal.ZERO) { previous, row ->
            assertDecimal(previous + row.total, row.balance, "entry ${row.belegNr} chains off the one before: $rows")
            row.balance
        }
    }

    /** No fiscal entry is unlocked with a closing, and no locked fiscal entry lacks one. */
    fun assertNoStrandedEntry() {
        val fiscal = rowsOf(ladenkasse())
        fiscal.forEach { row ->
            if (row.locked) {
                assertNotNull(row.zBonId, "a locked fiscal entry belongs to a closing: $row — $fiscal")
            } else {
                assertNull(row.zBonId, "an unlocked fiscal entry carries no closing: $row — $fiscal")
            }
        }
    }

    fun assertInsufficientCash(refusal: Throwable?) {
        assertTrue(
            refusal is PosException && refusal.code == PosErrorCode.KASSENBUCH_INSUFFICIENT_CASH,
            "the refusal is the Kassenminus guard, not some other error: $refusal",
        )
    }

    fun assertDecimal(
        expected: BigDecimal,
        actual: BigDecimal,
        message: String,
    ) = assertEquals(0, expected.compareTo(actual), "$message: expected $expected, got $actual")
}
