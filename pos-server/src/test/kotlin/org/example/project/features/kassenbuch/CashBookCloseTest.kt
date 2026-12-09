package org.example.project.features.kassenbuch

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.enums.kassenbuch.CashBookCloseInterval
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.features.document.domain.models.GeneratedPdfFile
import org.example.project.features.document.domain.service.PdfGenerationService
import org.example.project.features.kassenbuch.data.repository.CashBookCloseRepositoryImpl
import org.example.project.features.kassenbuch.data.repository.CashBookRecordRepositoryImpl
import org.example.project.features.kassenbuch.data.repository.KassenbuchRecordRepositoryImpl
import org.example.project.features.kassenbuch.data.service.CashBookCloseServiceImpl
import org.example.project.features.kassenbuch.data.service.KassenbuchDocumentLinks
import org.example.project.features.kassenbuch.domain.service.CashBookCloseService
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.EngineEigenbelegPdf
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.backdateHeader
import org.example.project.testutils.seed.closing.cashBookWithInterval
import org.example.project.testutils.seed.closing.documentRow
import org.example.project.testutils.seed.closing.header
import org.example.project.testutils.seed.closing.headerCount
import org.example.project.testutils.seed.closing.kassensturz
import org.example.project.testutils.seed.currentBalance
import org.example.project.testutils.seed.kassenbuchDocuments
import org.example.project.testutils.seed.kassenbuchEntry
import org.example.project.testutils.seed.nextBelegNr
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Task 20 covers the Kassensturz **preview** (read-only). Task 21 covers **close**: counting,
 * booking the difference, and locking the period.
 */
@Tag("testdb")
class CashBookCloseTest {
    private lateinit var db: TestDbScope
    private lateinit var closeService: CashBookCloseServiceImpl
    private var shopId = 0L
    private lateinit var employeeId: UUID

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
        closeService =
            db.engine.let { engine ->
                val records = KassenbuchRecordRepositoryImpl(engine)
                val documents = db.seed.kassenbuchDocuments(pdfGenerationService = fakePdfGenerationService)
                CashBookCloseServiceImpl(
                    books = CashBookRecordRepositoryImpl(engine, ::currentTimeStamp),
                    closes = CashBookCloseRepositoryImpl(engine),
                    kassenbuch = records,
                    writer = db.seed.repository(),
                    links = KassenbuchDocumentLinks(records, documents),
                    employees = db.seed.repository(),
                    documents = documents,
                    engine = engine,
                    tx = engine.transactor,
                )
            }
        shopId = db.seed.shop().shopId
        employeeId = db.seed.admin().id
    }

    @AfterEach
    fun teardown() = db.close()

    // -------------------------------------------------------------------------
    // Fakes — modeled on CashBookTransferTest's fixture
    // -------------------------------------------------------------------------

    private var docCounter = 0

    private fun newDocumentId(filename: String): Long =
        db.seed.documentRow(filename, "/tmp/test/${++docCounter}-$filename", "hash-$docCounter-$filename", employeeId)

    /**
     * PdfGenerationService fake. The close renders its difference Eigenbeleg outside any transaction and records its
     * row (a real `documents` row) in the close's locked transaction (fiscal slice 4, lead ruling 1).
     */
    private val fakePdfGenerationService: PdfGenerationService by lazy {
        @Suppress("UNCHECKED_CAST")
        Proxy.newProxyInstance(
            PdfGenerationService::class.java.classLoader,
            arrayOf(PdfGenerationService::class.java),
        ) { _, method, args ->
            when (method.name) {
                "renderEigenbelegPdf" -> EngineEigenbelegPdf(db.engine).render("kassensturz-eigenbeleg.pdf")
                "recordGeneratedPdf" -> EngineEigenbelegPdf(db.engine).record(args!![0] as GeneratedPdfFile, args[2] as UUID, ::newDocumentId)
                else -> throw NotImplementedError("PdfGenerationService.${method.name} should not be called")
            }
        } as PdfGenerationService
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun deposit(
        bookId: Long,
        amount: String,
        belegDatum: String = "01.08.2026",
    ): Long =
        db.seed.kassenbuchEntry(
            shopId = shopId,
            employeeId = employeeId,
            headerData =
                KassenbuchDto.KassenbuchData(
                    entryType = KassenbuchEntryType.CASH_DEPOSIT,
                    belegNr = db.seed.nextBelegNr(shopId, bookId),
                    vorzBetrag = amount,
                    belegDatum = belegDatum,
                    belegtext = "Test",
                    cashBookId = bookId,
                ),
            lineItemsData = listOf(KassenbuchDto.LineItemData(vorzBetrag = amount, ustSatz = null)),
        )

    /** Backdates a header's createdAt so a period can be built that genuinely ended in the past. */
    private fun backdate(
        headerId: Long,
        at: LocalDateTime,
    ) = db.seed.backdateHeader(headerId, at)

    private fun header(id: Long) = db.seed.header(id)

    private fun closeCount() = db.sql.long("SELECT count(*) FROM cash_book_close")

    private fun close(
        bookId: Long,
        countedBalance: String,
        notes: String? = null,
    ) = runBlocking {
        closeService.close(
            employeeId = employeeId.toString(),
            cashBookId = bookId,
            countedBalance = BigDecimal(countedBalance),
            notes = notes,
        )
    }

    // -------------------------------------------------------------------------
    // Task 20 — preview
    // -------------------------------------------------------------------------

    @Test
    fun `preview derives periodStart from the book's first entry when never closed`() {
        val tresor = db.seed.cashBook(shopId, "Tresor", false, "1010").id

        deposit(tresor, "100.00")
        deposit(tresor, "50.00")
        val today = currentTimeStamp().date.toString()

        val preview = runBlocking { closeService.preview(tresor) }

        assertEquals(today, preview.periodStart, "periodStart must be the date of the book's first entry")
        assertEquals(
            0,
            BigDecimal("150.00").compareTo(BigDecimal(preview.bookBalance)),
            "bookBalance must be the book's current running balance",
        )
    }

    @Test
    fun `preview derives periodStart from the previous close`() {
        val tresor = db.seed.cashBook(shopId, "Tresor", false, "1010").id
        deposit(tresor, "20.00")

        val previousPeriodEnd = LocalDate(2026, 7, 15)
        db.seed.kassensturz(tresor, previousPeriodEnd, employeeId, bookBalance = "20.00", countedBalance = "20.00")

        val preview = runBlocking { closeService.preview(tresor) }

        assertEquals(
            "2026-07-16",
            preview.periodStart,
            "periodStart must be the day AFTER the previous close's periodEnd",
        )
    }

    @Test
    fun `preview refuses the fiscal book`() {
        val kasse = db.seed.fiscalBook(shopId).id

        assertFailsWith<PosException> {
            runBlocking { closeService.preview(kasse) }
        }
        Unit
    }

    // -------------------------------------------------------------------------
    // Task 21 — close
    // -------------------------------------------------------------------------

    @Test
    fun `a shortage books CASH_SHORTAGE and the book then matches the count`() {
        val tresor = db.seed.cashBook(shopId, "Tresor", false, "1010").id
        deposit(tresor, "5000.00")

        val result = close(tresor, "4950.00")

        assertNotNull(result.differenceHeaderId, "a non-zero difference must book an entry")
        run {
            val header = header(result.differenceHeaderId!!)
            assertEquals(KassenbuchEntryType.CASH_SHORTAGE, header.entryType)
            assertEquals(0, BigDecimal("-50.00").compareTo(header.totalAmount))
            assertNotNull(header.linkedDocumentId, "the difference entry must carry a mandatory Eigenbeleg")
            assertEquals(0, BigDecimal("4950.00").compareTo(db.seed.currentBalance(shopId, tresor)))
        }
    }

    @Test
    fun `a surplus books CASH_SURPLUS`() {
        val tresor = db.seed.cashBook(shopId, "Tresor", false, "1010").id
        deposit(tresor, "5000.00")

        val result = close(tresor, "5050.00")

        assertNotNull(result.differenceHeaderId, "a non-zero difference must book an entry")
        run {
            val header = header(result.differenceHeaderId!!)
            assertEquals(KassenbuchEntryType.CASH_SURPLUS, header.entryType)
            assertEquals(0, BigDecimal("50.00").compareTo(header.totalAmount))
            assertNotNull(header.linkedDocumentId, "the difference entry must carry a mandatory Eigenbeleg")
            assertEquals(0, BigDecimal("5050.00").compareTo(db.seed.currentBalance(shopId, tresor)))
        }
    }

    @Test
    fun `a matching count books no difference entry`() {
        val tresor = db.seed.cashBook(shopId, "Tresor", false, "1010").id
        deposit(tresor, "5000.00")
        val countBefore = db.headerCount(tresor)

        val result = close(tresor, "5000.00")

        assertNull(result.differenceHeaderId, "a matching count must not book a difference entry")
        run {
            val countAfter = db.headerCount(tresor)
            assertEquals(countBefore, countAfter, "a matching count must create no new header")
        }
    }

    @Test
    fun `the difference entry is locked even when the period ended in the past`() {
        // Trap test: close() runs TODAY, but the period it resolves to ended weeks ago. The
        // difference entry it books is stamped createdAt = NOW, not periodEnd, so a lock
        // predicate scoped to `createdAt <= periodEnd` would silently skip the very row it just
        // created, stranding it isLocked=false forever (no repair path).
        val tresor =
            db.seed.cashBookWithInterval(shopId, "Tresor", false, "1010", CashBookCloseInterval.MONTHLY).id
        val headerId = deposit(tresor, "5000.00", "15.07.2026")
        backdate(headerId, LocalDateTime(2026, 7, 15, 10, 0))

        // Sanity: the resolved period must genuinely be in the past, or this test proves nothing.
        val preview = runBlocking { closeService.preview(tresor) }
        assertEquals("2026-07-31", preview.periodEnd, "the period must end in July, well before today")

        val result = close(tresor, "4950.00")

        assertNotNull(result.differenceHeaderId, "a non-zero difference must book an entry")
        run {
            val diffHeader = header(result.differenceHeaderId!!)
            assertTrue(
                diffHeader.isLocked,
                "the difference entry must be locked even though its createdAt is after periodEnd",
            )
        }
    }

    @Test
    fun `entries after periodEnd stay unlocked`() {
        val tresor =
            db.seed.cashBookWithInterval(shopId, "Tresor", false, "1010", CashBookCloseInterval.MONTHLY).id
        val withinPeriod = deposit(tresor, "5000.00", "15.07.2026")
        backdate(withinPeriod, LocalDateTime(2026, 7, 15, 10, 0))
        val afterPeriod = deposit(tresor, "10.00", "01.08.2026")
        backdate(afterPeriod, LocalDateTime(2026, 8, 1, 9, 0))

        close(tresor, "5000.00")

        run {
            assertTrue(
                header(withinPeriod).isLocked,
                "the entry inside the closed period must be locked",
            )
            assertTrue(
                !header(afterPeriod).isLocked,
                "an entry dated after periodEnd must stay unlocked",
            )
        }
    }

    @Test
    fun `the difference entry is never TSE-signed`() {
        val tresor = db.seed.cashBook(shopId, "Tresor", false, "1010").id
        deposit(tresor, "5000.00")

        val result = close(tresor, "4990.00")

        assertNotNull(result.differenceHeaderId, "a non-zero difference must book an entry")
        run {
            val header = header(result.differenceHeaderId!!)
            assertEquals(TseSigningStatus.NOT_APPLICABLE, header.tseSigningStatus)
            assertNull(header.tseTransactionId)
        }
    }

    @Test
    fun `closing one book does not lock another book's entries`() {
        // Second-writer invariant (KassenbuchHeaderTable.isLocked KDoc): the lock predicate must
        // be scoped to the ONE book being closed, structurally incapable of touching another
        // book's rows even when both are due for the exact same period.
        val tresor1 =
            db.seed.cashBookWithInterval(shopId, "Tresor 1", false, "1010", CashBookCloseInterval.MONTHLY).id
        val tresor2 =
            db.seed.cashBookWithInterval(shopId, "Tresor 2", false, "1020", CashBookCloseInterval.MONTHLY).id
        val header1 = deposit(tresor1, "5000.00", "15.07.2026")
        backdate(header1, LocalDateTime(2026, 7, 15, 10, 0))
        val header2 = deposit(tresor2, "3000.00", "15.07.2026")
        backdate(header2, LocalDateTime(2026, 7, 15, 10, 0))

        close(tresor1, "5000.00")

        run {
            assertTrue(header(header1).isLocked, "tresor1's entry must be locked")
            assertTrue(
                !header(header2).isLocked,
                "tresor2's entry must stay untouched by tresor1's close",
            )
        }
    }

    @Test
    fun `closing again with no day elapsed is refused, not booked as a second Kassensturz`() {
        val tresor = db.seed.cashBook(shopId, "Tresor", false, "1010").id
        deposit(tresor, "5000.00")

        // First close settles everything through today and books the -50 shortage.
        close(tresor, "4950.00")
        val headersAfterFirst =
            db.headerCount(tresor)
        val closesAfterFirst = closeCount()

        // Second close on the same day derives periodStart = tomorrow against periodEnd = today.
        // Unguarded this wrote an inverted-period row AND booked another difference — letting an
        // operator re-count at will, moving the balance each time.
        val error = assertFailsWith<PosException> { close(tresor, "4000.00") }
        assertTrue(
            error.message!!.contains("nothing new to close"),
            "the refusal must name the cause, got: ${error.message}",
        )

        run {
            assertEquals(
                headersAfterFirst,
                db.headerCount(tresor),
                "a refused close must book no second difference entry",
            )
            assertEquals(closesAfterFirst, closeCount(), "and must write no close row")
            assertEquals(
                0,
                java.math.BigDecimal("4950.00").compareTo(db.seed.currentBalance(shopId, tresor)),
                "the balance must still be the first close's counted figure",
            )
        }
    }

    @Test
    fun `a same-day Kassensturz is allowed once new entries were booked after the first (T9-11)`() {
        // The refusal above must not become a lockout: entries booked after today's close are
        // unlocked, block every Stammdaten edit, and only a Kassensturz of this book can lock them.
        // Before T9-11 that close was refused until tomorrow ("nothing new to close").
        val tresor = db.seed.cashBook(shopId, "Tresor", false, "1010").id
        deposit(tresor, "5000.00")
        close(tresor, "5000.00")
        val later = deposit(tresor, "-20.00")
        val today = currentTimeStamp().date.toString()

        val preview = runBlocking { closeService.preview(tresor) }
        assertEquals(today, preview.periodStart, "the follow-up close covers today again")
        assertEquals(today, preview.periodEnd)
        assertEquals(0, BigDecimal("4980.00").compareTo(BigDecimal(preview.bookBalance)))

        val second = close(tresor, "4970.00")

        assertNotNull(second.differenceHeaderId, "the second count's shortage is booked")
        run {
            assertTrue(header(later).isLocked, "the entry booked after the first close is locked")
            assertTrue(
                db.sql.longs("SELECT id FROM kassenbuch_header WHERE cash_book_id = ?", tresor).all { header(it).isLocked },
                "nothing of the Tresor stays open",
            )
            assertEquals(2, closeCount().toInt())
        }
        // And with nothing new since, a third close is refused again.
        val error = assertFailsWith<PosException> { close(tresor, "4970.00") }
        assertTrue(error.message!!.contains("nothing new to close"), error.message)
    }

    @Test
    fun `the service exposes no way to reopen a close`() {
        // GoBD: a closed period is corrected by Storno entries in the NEXT period, never by
        // reopening. The guarantee is structural — there is no such method to call.
        val methods =
            CashBookCloseService::class.java.methods
                .map { it.name }
                .toSet()
        assertEquals(
            setOf("preview", "close"),
            methods.filter { it in setOf("preview", "close", "reopen", "delete", "update", "unlock") }.toSet(),
            "CashBookCloseService must expose only preview and close, got: $methods",
        )
    }
}
