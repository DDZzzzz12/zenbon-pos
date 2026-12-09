package org.example.project.testutils.seed.closing

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.kassenbuch.CashBookCloseInterval
import org.example.project.features.document.domain.models.NewDocument
import org.example.project.features.document.domain.repository.DocumentRecordRepository
import org.example.project.features.kassenbuch.domain.models.CashBookCloseRecord
import org.example.project.features.kassenbuch.domain.models.CashBookRecord
import org.example.project.features.kassenbuch.domain.models.KassenbuchHeaderRecord
import org.example.project.features.kassenbuch.domain.models.KassenbuchLineItemRecord
import org.example.project.features.kassenbuch.domain.models.NewCashBook
import org.example.project.features.kassenbuch.domain.models.NewCashBookClose
import org.example.project.features.kassenbuch.domain.repository.CashBookCloseRepository
import org.example.project.features.kassenbuch.domain.repository.CashBookRecordRepository
import org.example.project.features.kassenbuch.domain.repository.KassenbuchRecordRepository
import org.example.project.testutils.seed.FiscalRows
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.firstShop
import org.example.project.testutils.seed.kassenbuchDocumentLinks
import org.example.project.utils.formatter.currentTimeStamp
import java.math.BigDecimal
import java.util.UUID

// Z-Bon and Kassenbuch fixtures and reads on TestDb (step 5 S4h): what the zBon and kassenbuch tests read through the
// `KassenbuchHeader`/`CashBook`/`CashBookClose` entities, through the production repositories instead.

/** The hand-shaped fiscal rows (S4b's [FiscalRows]) on this scope's engine. */
val TestDbScope.fiscalRows: FiscalRows get() = FiscalRows(seed.rows)

/** Kassenbuch header [id] as stored (`KassenbuchHeader.findById`). */
fun TestSeed.header(id: Long): KassenbuchHeaderRecord = read { repository<KassenbuchRecordRepository>().findHeader(id) } ?: error("no Kassenbuch header $id")

/** The lines of header [id], by line number (`KassenbuchHeader.lineItems`). */
fun TestSeed.linesOf(id: Long): List<KassenbuchLineItemRecord> =
    read { repository<KassenbuchRecordRepository>().linesOf(listOf(id))[id].orEmpty() }.sortedBy { it.lineNumber }

/**
 * A Kassensturz row of book [cashBookId] over the month of [periodEnd] (`CashBookClose.new` of the H2 tests), written
 * through `CashBookCloseRepository.create`, closed now by [closedBy], `difference = counted − book`.
 */
fun TestSeed.kassensturz(
    cashBookId: Long,
    periodEnd: LocalDate,
    closedBy: UUID,
    bookBalance: String = "500.00",
    countedBalance: String = "495.00",
    periodStart: LocalDate = LocalDate(periodEnd.year, periodEnd.month, 1),
    differenceHeaderId: Long? = null,
    closedAt: LocalDateTime = currentTimeStamp(),
): CashBookCloseRecord =
    write {
        repository<CashBookCloseRepository>().create(
            NewCashBookClose(
                cashBookId = cashBookId,
                periodStart = periodStart,
                periodEnd = periodEnd,
                bookBalance = BigDecimal(bookBalance),
                countedBalance = BigDecimal(countedBalance),
                difference = BigDecimal(countedBalance).subtract(BigDecimal(bookBalance)),
                differenceHeaderId = differenceHeaderId,
                closedBy = closedBy,
                closedAt = closedAt,
                notes = null,
            ),
        )
    }

/** `createTestCashBook` with a close interval: a book of [shopId] through `CashBookRecordRepository.create`, no cost centres. */
fun TestSeed.cashBookWithInterval(
    shopId: Long,
    name: String,
    isFiscal: Boolean,
    datevAccount: String,
    closeInterval: CashBookCloseInterval,
): CashBookRecord = write { repository<CashBookRecordRepository>().create(NewCashBook(shopId, name, isFiscal, datevAccount, null, null, closeInterval)) }

/** Sets header [headerId]'s `created_at` to [at] (the H2 tests' `KassenbuchHeader.createdAt = …`; no writer backdates). */
fun TestSeed.backdateHeader(
    headerId: Long,
    at: LocalDateTime,
) = check(rows.update("kassenbuch_header", mapOf("created_at" to at), mapOf("id" to headerId)) == 1L) { "no header $headerId" }

/** The number of Kassenbuch headers of book [cashBookId]. */
fun TestDbScope.headerCount(cashBookId: Long): Long = sql.long("SELECT count(*) FROM kassenbuch_header WHERE cash_book_id = ?", cashBookId)

/**
 * `TestDocumentRows.insert` with the H2 tests' fixed shape (an uploaded INVOICE pdf of 1024 bytes, uploaded now by
 * [uploadedBy]), through `DocumentRecordRepository.create`. Runs in the caller's transaction when one is open on this
 * thread (the fake `recordGeneratedPdf` calls it inside the writer's), else in its own; its id.
 */
fun TestSeed.documentRow(
    filename: String,
    filePath: String,
    contentHash: String,
    uploadedBy: UUID,
    fileType: String = "INVOICE",
): Long {
    val document = NewDocument(filename, fileType, filePath, 1024L, currentTimeStamp(), uploadedBy, contentHash)
    return documentRow(document)
}

/** [document] through `DocumentRecordRepository.create`, in the caller's transaction when one is open, else its own; its id. */
fun TestSeed.documentRow(document: NewDocument): Long {
    val engine = repository<org.example.project.db.DatabaseEngine>()
    return if (engine.transactor.isInTransaction()) {
        repository<DocumentRecordRepository>().create(document).id
    } else {
        write { repository<DocumentRecordRepository>().create(document).id }
    }
}

/** The headers of transfer [transferId] (`KassenbuchHeader.find { transferId eq … }`). */
fun TestSeed.headersOfTransfer(transferId: String): List<KassenbuchHeaderRecord> =
    read { repository<KassenbuchRecordRepository>().findByTransferId(transferId) }

/**
 * Runs the raw statement [sql] in its own write transaction: for a test that replays a migration's statement verbatim
 * over the rows it seeded (no repository writes a historic shape). Returns the affected row count.
 */
fun TestDbScope.execSql(sql: String): Long = seed.write { engine.driver.execute(null, sql, 0).value }

/** Every Kassenbuch header id, ascending. */
fun TestDbScope.headerIds(): List<Long> = sql.longs("SELECT id FROM kassenbuch_header ORDER BY id")

/** Every Kassenbuch header, by id (`KassenbuchHeader.all()`). */
fun TestDbScope.headers(): List<KassenbuchHeaderRecord> = headerIds().map { seed.header(it) }

/**
 * `TestData.fundCashBook`: one plain CASH_DEPOSIT of [amount] into book [cashBookId] (null = the fiscal Ladenkasse) of
 * the first shop, booked by the terminal-device employee — the first employee a booted install holds, which the H2
 * fixture's `Employee.all().first()` stood for (as `SeededTippedDay.fund` books it).
 */
fun TestSeed.fundFirstShop(
    amount: String,
    cashBookId: Long? = null,
) = fundCashBook(
    firstShop().shopId,
    employeeByUsername(org.example.project.features.terminal.domain.TerminalEmployee.USERNAME).id,
    amount,
    cashBookId,
)

/** An active, non-cash tender that opens a receivable (`PaymentTypeRepository.createPaymentType`, `createsReceivable`). */
fun TestSeed.receivableTender(name: String): org.example.project.features.payment.domain.models.PaymentTypeRecord =
    write {
        repository<org.example.project.features.payment.domain.repository.PaymentTypeRepository>()
            .createPaymentType(name, isCash = false, isActive = true, createsReceivable = true)
    }

/** Links document [documentId] to header [headerId] through the production `KassenbuchDocumentLinks` (no PDF service needed). */
fun TestSeed.linkDocument(
    headerId: Long,
    documentId: Long,
) = write { kassenbuchDocumentLinks().link(headerId, documentId) }
