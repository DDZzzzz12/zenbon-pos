package org.example.project.features.kassenbuch

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.domain.dto.kassenbuch.CashBookDto
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.enums.kassenbuch.CashBookCloseInterval
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.core.error.PosErrorCode
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.kassenbuch.data.repository.CashBookCloseRepositoryImpl
import org.example.project.features.kassenbuch.data.repository.CashBookRecordRepositoryImpl
import org.example.project.features.kassenbuch.data.repository.KassenbuchRecordRepositoryImpl
import org.example.project.features.kassenbuch.data.service.CashBookCloseServiceImpl
import org.example.project.features.kassenbuch.data.service.CashBookTransferServiceImpl
import org.example.project.features.kassenbuch.data.service.KassenbuchDocumentLinks
import org.example.project.features.kassenbuch.data.service.KassenbuchEntryWriter
import org.example.project.features.kassenbuch.data.service.PrerenderedEigenbelege
import org.example.project.features.kassenbuch.domain.KassenbuchEntryDrafts
import org.example.project.features.kassenbuch.domain.models.EigenbelegContent
import org.example.project.features.kassenbuch.domain.models.NewCashBook
import org.example.project.features.kassenbuch.domain.models.NewKassenbuchEntry
import org.example.project.features.kassenbuch.domain.models.RenderedEigenbeleg
import org.example.project.features.kassenbuch.domain.repository.KassenbuchRecordRepository
import org.example.project.features.kassenbuch.domain.service.KassenbuchDocuments
import org.example.project.features.payment.data.repository.PaymentTypeRepositoryImpl
import org.example.project.features.setup.domain.models.ShopInfoRecord
import org.example.project.features.tse.domain.factory.TseServiceFactory
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.ClosingDocuments
import org.example.project.testutils.seed.closing.execSql
import org.example.project.testutils.seed.drawerCashDerivation
import org.example.project.testutils.seed.kassenbuchDocuments
import org.example.project.testutils.seed.kassenbuchTseSigner
import org.example.project.testutils.seed.nextBelegNr
import org.example.project.testutils.seed.operationAuditor
import org.example.project.testutils.seed.tseVorgangSigner
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Fiscal slice 4, lead ruling 1, on the cash transfer and its reversal and on the cash-book close (H2): the
 * Eigenbelege are rendered with no transaction open, before the locked transaction; that transaction re-derives the
 * legs (or the close) under `CASH_LEDGER` and records the document rows together with the entries only when the
 * rendered PDFs still name what it books. A number or balance changed during the render supersedes the attempt (its
 * files stay, unrecorded); five supersessions in a row are a 409 naming the book whose own number moved; a guard
 * refusal in the pre-check renders nothing, and one seen only under the lock leaves the files and writes no row.
 *
 * [SpyDocuments] renders nothing real: each render is a fabricated file, each record a real `documents` row.
 */
@DisplayName("Cash transfers and the cash-book close render their Eigenbelege before the locked transaction")
@Tag("testdb")
class PrerenderedEigenbelegTest {
    private lateinit var db: TestDbScope

    private lateinit var shop: ShopInfoRecord
    private lateinit var employee: EmployeeRecord
    private lateinit var docs: SpyDocuments
    private lateinit var records: TxSpyRecords
    private lateinit var writer: KassenbuchEntryWriter
    private lateinit var service: CashBookTransferServiceImpl
    private lateinit var closeService: CashBookCloseServiceImpl
    private val books by lazy { CashBookRecordRepositoryImpl(db.engine, ::currentTimeStamp) }
    private var tresor = 0L
    private var bank = 0L

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
        shop = db.seed.shop()
        employee = db.seed.admin()
        records = TxSpyRecords(KassenbuchRecordRepositoryImpl(db.engine))
        writer = KassenbuchEntryWriter(records, books, PaymentTypeRepositoryImpl(db.engine), ::currentTimeStamp)
        docs = SpyDocuments(db.seed.kassenbuchDocuments(), employee.id)
        val engine = db.engine
        service =
            CashBookTransferServiceImpl(
                books = books,
                records = records,
                writer = writer,
                links = KassenbuchDocumentLinks(records, docs),
                employees = db.seed.repository(),
                terminalRepository = failing(),
                documents = docs,
                tseSigner =
                    db.seed.kassenbuchTseSigner(
                        disabledTse,
                        TseServiceFactory(failing(), db.seed.tseVorgangSigner(failing(), failing(), failing())),
                        failing(),
                    ),
                configManager = disabledTse,
                auditor = db.seed.operationAuditor(),
                tx = engine.transactor,
                engine = engine,
                drawer = db.seed.drawerCashDerivation(),
            )
        closeService =
            CashBookCloseServiceImpl(
                books = books,
                closes = CashBookCloseRepositoryImpl(engine),
                kassenbuch = records,
                writer = writer,
                links = KassenbuchDocumentLinks(records, docs),
                employees = db.seed.repository(),
                documents = docs,
                engine = engine,
                tx = engine.transactor,
            )
        run {
            tresor = books.create(newBook("Tresor")).id
            bank = books.create(newBook("Bank")).id
        }
        book(tresor, "100.00")
    }

    @AfterEach
    fun teardown() = db.close()

    @Test
    fun `the PDFs are rendered with no transaction open and their rows recorded in the legs' transaction`() {
        val response = runBlocking { service.createTransfer(emp(), null, transfer("40.00")) }

        assertEquals(listOf(false, false), docs.renders.map { it.inTransaction }, "both renders run with no transaction open")
        assertEquals(2, docs.records.size, "both rows recorded")
        val legTransactions = records.inserts.takeLast(2).distinct()
        assertEquals(1, legTransactions.size, "both legs in one transaction")
        assertEquals(legTransactions, docs.records.map { it.transaction }.distinct(), "the rows in the legs' transaction")
        assertEquals(
            listOf(response.fromBelegNr, response.toBelegNr),
            docs.renders.map { it.content.belegNr },
            "each PDF names its leg's number",
        )
        assertEquals(listOf(response.fromLegHeaderId, response.toLegHeaderId).map(::linkOf), docs.records.map { it.documentId })
    }

    @Test
    fun `a booking that takes the Beleg number during the render re-renders once and books both legs with their own numbers`() {
        val documentsBefore = documentRows()
        var intruder: String? = null
        docs.onRender = { n -> if (n == 1) intruder = book(tresor, "1.00") }

        val response = runBlocking { service.createTransfer(emp(), null, transfer("40.00")) }

        assertEquals(4, docs.renders.size, "two renders per attempt, two attempts")
        val (superseded, booked) = docs.renders.chunked(2)
        assertEquals(intruder, superseded.first().content.belegNr, "the first attempt rendered the number the intruder took")
        assertEquals(listOf(response.fromBelegNr, response.toBelegNr), booked.map { it.content.belegNr }, "the legs' numbers are the PDFs'")
        assertTrue(response.fromBelegNr != intruder, "the out leg got its own number")
        assertEquals(booked.map { it.relativePath }, docs.records.map { it.relativePath }, "only the second attempt's files are recorded")
        assertEquals(2, docs.renders.size - docs.records.size, "two orphan files, no row")
        assertEquals(2, documentRows() - documentsBefore, "exactly two document rows")
        assertEquals(listOf(response.fromLegHeaderId, response.toLegHeaderId).map(::linkOf), docs.records.map { it.documentId })
    }

    @Test
    fun `a reversal whose Storno number is taken during the render re-renders and books its pair with its own numbers`() {
        val original = runBlocking { service.createTransfer(emp(), null, transfer("40.00")) }
        docs.reset()
        var intruder: String? = null
        docs.onRender = { n -> if (n == 1) intruder = book(tresor, "1.00") }

        val response = runBlocking { service.reverseTransfer(emp(), null, original.transferId, "Falsch gebucht") }

        assertEquals(4, docs.renders.size, "two attempts")
        assertEquals(
            intruder,
            docs.renders
                .first()
                .content.belegNr,
        )
        assertEquals(listOf(response.fromBelegNr, response.toBelegNr), docs.renders.drop(2).map { it.content.belegNr })
        assertEquals(2, docs.records.size)
        assertEquals(listOf(response.fromLegHeaderId, response.toLegHeaderId).map(::linkOf), docs.records.map { it.documentId })
    }

    @Test
    fun `five supersessions in a row end in the 409 and write nothing`() {
        val documentsBefore = documentRows()
        val headersBefore = headerCount()
        // Every attempt's first render loses its number to another booking.
        docs.onRender = { n -> if (n % 2 == 1) book(tresor, "1.00") }

        val refusal = assertRefused { service.createTransfer(emp(), null, transfer("40.00")) }

        assertEquals(PosErrorCode.VALIDATION_FAILED, refusal.code)
        assertEquals(HttpStatusCode.Conflict, refusal.httpStatus)
        assertEquals("Cash book 'Tresor' changed while its Eigenbeleg was rendered; please try again", refusal.message)
        assertEquals(10, docs.renders.size, "five attempts, two renders each")
        assertEquals(0, docs.records.size, "no row recorded")
        assertEquals(0, documentRows() - documentsBefore, "no document row")
        assertEquals(5, headerCount() - headersBefore, "only the five intruding bookings, no leg")
        assertEquals(0, transferLegCount(), "no leg")
    }

    @Test
    fun `a Kassenminus or compatibility refusal renders nothing`() {
        val insufficient = assertRefused { service.createTransfer(emp(), null, transfer("1000.00")) }
        assertEquals(PosErrorCode.KASSENBUCH_INSUFFICIENT_CASH, insufficient.code)

        db.execSql("UPDATE cash_book SET is_active = FALSE WHERE id = $bank")
        val inactive = assertRefused { service.createTransfer(emp(), null, transfer("10.00")) }
        assertEquals("Both cash books must be active", inactive.message)
        assertEquals(HttpStatusCode.BadRequest, inactive.httpStatus)

        assertEquals(0, docs.renders.size, "no refusal rendered anything")
        assertEquals(0, transferLegCount())
    }

    @Test
    fun `a transfer whose target book's number alone moved names the target book in the 409`() {
        // Every attempt's first render loses the IN leg's number to a booking in the target book only; the OUT leg's
        // content changes too (its description names the IN leg's number), but its own number does not.
        docs.onRender = { n -> if (n % 2 == 1) book(bank, "1.00") }

        val refusal = assertRefused { service.createTransfer(emp(), null, transfer("40.00")) }

        assertEquals(HttpStatusCode.Conflict, refusal.httpStatus)
        assertEquals("Cash book 'Bank' changed while its Eigenbeleg was rendered; please try again", refusal.message)
        assertEquals(10, docs.renders.size)
        assertEquals(0, docs.records.size)
    }

    @Test
    fun `a transfer refused only under the lock leaves its rendered files and writes no row`() {
        val documentsBefore = documentRows()
        // The first render's side effect: the Tresor pays out 70.00, so the 40.00 transfer no longer fits under the lock.
        docs.onRender = { n -> if (n == 1) book(tresor, "-70.00") }

        val refusal = assertRefused { service.createTransfer(emp(), null, transfer("40.00")) }

        assertEquals(PosErrorCode.KASSENBUCH_INSUFFICIENT_CASH, refusal.code)
        assertEquals(2, docs.renders.size, "both legs rendered once, before the lock")
        assertEquals(0, docs.records.size, "no row recorded")
        assertEquals(0, documentRows() - documentsBefore, "the two files stay orphans")
        assertEquals(0, transferLegCount(), "no leg")
    }

    @Test
    fun `a close renders its difference Eigenbeleg with no transaction open and records it in the close's transaction`() {
        val response = runBlocking { closeService.close(emp(), tresor, BigDecimal("90.00"), notes = null) }

        val render = docs.renders.single()
        assertEquals(false, render.inTransaction)
        assertEquals("-10,00 EUR", render.content.amount)
        val record = docs.records.single()
        assertEquals(records.inserts.last(), record.transaction, "the row in the difference entry's transaction")
        val headerId = assertNotNull(response.differenceHeaderId)
        assertEquals(record.documentId, linkOf(headerId))
        assertEquals(render.content.belegNr, run { records.findHeader(headerId)!!.belegNr })
    }

    @Test
    fun `a close whose book changed during the render re-derives the difference and its Eigenbeleg`() {
        val documentsBefore = documentRows()
        var intruder: String? = null
        docs.onRender = { n -> if (n == 1) intruder = book(tresor, "5.00") }

        val response = runBlocking { closeService.close(emp(), tresor, BigDecimal("90.00"), notes = null) }

        assertEquals(2, docs.renders.size, "one render per attempt, two attempts")
        val (superseded, booked) = docs.renders
        assertEquals(intruder, superseded.content.belegNr, "the first attempt rendered the number the intruder took")
        assertEquals("-10,00 EUR", superseded.content.amount)
        assertEquals("-15,00 EUR", booked.content.amount, "the difference re-derived from the book under the lock")
        assertTrue("Buch 105,00 EUR" in booked.content.description, booked.content.description)
        assertEquals("105.00", response.bookBalance)
        assertEquals("-15.00", response.difference)
        val headerId = assertNotNull(response.differenceHeaderId)
        assertEquals(booked.content.belegNr, run { records.findHeader(headerId)!!.belegNr }, "the entry's number is the PDF's")
        assertEquals(listOf(booked.relativePath), docs.records.map { it.relativePath }, "only the second attempt's file is recorded")
        assertEquals(1, documentRows() - documentsBefore, "exactly one document row")
        assertEquals(docs.records.single().documentId, linkOf(headerId))
        assertEquals(1, closeCount())
    }

    @Test
    fun `a close whose count now matches renders nothing on the retry`() {
        val documentsBefore = documentRows()
        // Counted 105.00 against a book of 100.00: a surplus, until the render's side effect books the missing 5.00.
        docs.onRender = { n -> if (n == 1) book(tresor, "5.00") }

        val response = runBlocking { closeService.close(emp(), tresor, BigDecimal("105.00"), notes = null) }

        assertEquals(1, docs.renders.size, "the retry has no difference to render")
        assertEquals(0, docs.records.size)
        assertEquals("0.00", response.difference)
        assertNull(response.differenceHeaderId)
        assertEquals(0, documentRows() - documentsBefore, "the first attempt's file stays an orphan")
        assertEquals(0, count("kassenbuch_header WHERE entry_type IN ('CASH_SURPLUS', 'CASH_SHORTAGE')"))
        assertEquals(1, closeCount())
    }

    @Test
    fun `five supersessions with no Eigenbeleg end in the 409 saying the book was closed or changed by someone else`() {
        // A close whose count matches the book renders nothing; only its binding (period, balance) can move. Each plan
        // derivation here gives a new binding, so the locked re-derivation never matches the pre-check (follow-up 16).
        val engine = db.engine
        var derivations = 0
        val refusal =
            assertRefused {
                PrerenderedEigenbelege(docs, engine.transactor, engine).book(
                    plan = { ++derivations },
                    contentsOf = { emptyList() },
                    bookNamesOf = { listOf("Tresor") },
                    bindingOf = { it },
                    write = { _, _ -> fail("a superseded attempt writes nothing") },
                )
            }

        assertEquals(PosErrorCode.VALIDATION_FAILED, refusal.code)
        assertEquals(HttpStatusCode.Conflict, refusal.httpStatus)
        assertEquals(
            "Cash book 'Tresor' was closed or changed by someone else in the meantime; please reload the screen and try again",
            refusal.message,
        )
        assertEquals(10, derivations, "five attempts, a pre-check and a locked derivation each")
        assertEquals(0, docs.renders.size, "nothing rendered")
    }

    @Test
    fun `a close refused only under the lock leaves its rendered file and writes no row`() {
        val documentsBefore = documentRows()
        val headersBefore = headerCount()
        // The first render's side effect: another Kassensturz of the Tresor, matching its book, closes everything.
        docs.onRender = { n -> if (n == 1) runBlocking { closeService.close(emp(), tresor, BigDecimal("100.00"), notes = null) } }

        val refusal = assertRefused { closeService.close(emp(), tresor, BigDecimal("90.00"), notes = null) }

        assertEquals(PosErrorCode.VALIDATION_FAILED, refusal.code)
        assertEquals(HttpStatusCode.UnprocessableEntity, refusal.httpStatus)
        assertTrue(refusal.message!!.startsWith("Cash book 'Tresor' has nothing new to close"), refusal.message)
        assertEquals(1, docs.renders.size)
        assertEquals(0, docs.records.size)
        assertEquals(0, documentRows() - documentsBefore, "the file stays an orphan")
        assertEquals(0, headerCount() - headersBefore, "no difference entry")
        assertEquals(1, closeCount(), "only the other close")
    }

    // ── rig ──────────────────────────────────────────────────────────────────────────────────────

    /** One render: what it said, its file, and whether a transaction was open. */
    private data class Render(
        val content: EigenbelegContent,
        val relativePath: String,
        val inTransaction: Boolean,
    )

    /** One record: the file it recorded, the row's id, and the transaction it ran in. */
    private data class Record(
        val relativePath: String,
        val documentId: Long,
        val transaction: Int,
    )

    /**
     * Renders a fabricated file (nothing written) and records a real `documents` row; [onRender] runs inside each
     * render (1-based count), as another request booking while this one renders would.
     */
    private inner class SpyDocuments(
        private val delegate: KassenbuchDocuments,
        private val uploadedBy: UUID,
    ) : KassenbuchDocuments by delegate {
        val renders = mutableListOf<Render>()
        val records = mutableListOf<Record>()
        var onRender: ((Int) -> Unit)? = null

        fun reset() {
            renders.clear()
            records.clear()
            onRender = null
        }

        override suspend fun renderEigenbeleg(content: EigenbelegContent): RenderedEigenbeleg {
            val path = "EIGENBELEGE/spy/render-${renders.size + 1}.pdf"
            renders += Render(content, path, db.engine.driver.currentTransaction() != null)
            onRender?.invoke(renders.size)
            return RenderedEigenbeleg(content, path.substringAfterLast('/'), path, 1024L, "spy-hash-${renders.size}", currentTimeStamp())
        }

        override fun recordEigenbeleg(rendered: RenderedEigenbeleg): Long {
            val tx = db.engine.driver.currentTransaction() ?: throw AssertionError("recordEigenbeleg must run in a transaction")
            val id =
                ClosingDocuments(db.seed)
                    .create(
                        filename = rendered.filename,
                        fileType = "EIGENBELEG",
                        filePath = rendered.relativePath,
                        fileSize = rendered.fileSize,
                        uploadedAt = rendered.uploadedAt,
                        uploadedBy = uploadedBy,
                        contentHash = rendered.contentHash,
                    ).id
            records += Record(rendered.relativePath, id, System.identityHashCode(tx))
            return id
        }
    }

    /** [inner], noting the transaction of every entry insert. */
    private inner class TxSpyRecords(
        private val inner: KassenbuchRecordRepository,
    ) : KassenbuchRecordRepository by inner {
        val inserts = mutableListOf<Int>()

        override fun insertEntry(
            entry: NewKassenbuchEntry,
            cashBookId: Long,
            openingBalance: BigDecimal,
            createdAt: LocalDateTime,
        ): Long {
            inserts += System.identityHashCode(db.engine.driver.currentTransaction())
            return inner.insertEntry(entry, cashBookId, openingBalance, createdAt)
        }
    }

    /** Books a deposit of [amount] into [bookId] in a transaction of its own; returns its Beleg-Nr. */
    private fun book(
        bookId: Long,
        amount: String,
    ): String =
        run {
            val belegNr = writer.nextBelegNr(bookId)
            writer.create(
                KassenbuchEntryDrafts.of(
                    shopId = shop.shopId,
                    employeeId = employee.id,
                    header =
                        KassenbuchDto.KassenbuchData(
                            entryType = KassenbuchEntryType.CASH_DEPOSIT,
                            belegNr = belegNr,
                            vorzBetrag = amount,
                            belegDatum = today(),
                            belegtext = "Einlage",
                            cashBookId = bookId,
                        ),
                    lines = listOf(KassenbuchDto.LineItemData(vorzBetrag = amount, ustSatz = null)),
                    status = TseSigningStatus.NOT_APPLICABLE,
                ),
            )
            belegNr
        }

    private fun newBook(name: String) =
        NewCashBook(
            shopId = shop.shopId,
            name = name,
            isFiscal = false,
            datevAccount = "1010",
            kost1 = null,
            kost2 = null,
            closeInterval = CashBookCloseInterval.MANUAL,
        )

    private fun transfer(amount: String) = CashBookDto.CreateTransferRequestDto(tresor, bank, amount, today(), note = "Abschöpfung")

    private fun emp() = employee.id.toString()

    private fun linkOf(headerId: Long): Long? = run { records.findHeader(headerId)?.linkedDocumentId }

    private fun documentRows(): Int = count("documents")

    private fun headerCount(): Int = count("kassenbuch_header")

    private fun closeCount(): Int = count("cash_book_close")

    private fun transferLegCount(): Int = count("kassenbuch_header WHERE transfer_id IS NOT NULL")

    private fun count(from: String): Int = db.sql.long("SELECT COUNT(*) FROM $from").toInt()

    private fun assertRefused(call: suspend () -> Any): PosException {
        try {
            runBlocking { call() }
        } catch (e: PosException) {
            return e
        }
        fail("the call succeeded")
    }

    @Suppress("DEPRECATION")
    private fun today(): String = currentTimeStamp().date.let { "%02d.%02d.%04d".format(it.dayOfMonth, it.monthNumber, it.year) }

    /** TSE disabled: both books are non-fiscal, so nothing is signed. */
    private val disabledTse: IShopConfigurationManager =
        Proxy.newProxyInstance(IShopConfigurationManager::class.java.classLoader, arrayOf(IShopConfigurationManager::class.java)) { _, method, _ ->
            when (method.name) {
                "getTseMode" -> TseMode.DISABLED
                "toString" -> "DisabledTse"
                else -> throw NotImplementedError("IShopConfigurationManager.${method.name} is not used by this test")
            }
        } as IShopConfigurationManager

    private inline fun <reified T : Any> failing(): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
            when (method.name) {
                "toString" -> "Failing${T::class.simpleName}"
                "hashCode" -> 0
                "equals" -> false
                else -> throw NotImplementedError("${T::class.simpleName}.${method.name} is not used by this test")
            }
        } as T
}
