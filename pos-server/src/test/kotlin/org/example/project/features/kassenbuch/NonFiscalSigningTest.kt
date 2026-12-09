package org.example.project.features.kassenbuch

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.tse.TseEntityType
import org.example.project.core.domain.enums.tse.TseLateSigningReason
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.core.error.PosErrorCode
import org.example.project.features.audit.domain.service.TransactionAuditService
import org.example.project.features.document.domain.models.GeneratedPdfFile
import org.example.project.features.document.domain.service.DocumentManagementService
import org.example.project.features.document.domain.service.PdfGenerationService
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.kassenbuch.data.repository.KassenbuchRecordRepositoryImpl
import org.example.project.features.kassenbuch.data.service.KassenbuchServiceImpl
import org.example.project.features.kassenbuch.domain.models.KassenbuchHeaderRecord
import org.example.project.features.kassenbuch.domain.repository.CashBookRecordRepository
import org.example.project.features.setup.domain.models.ShopInfoRecord
import org.example.project.features.tse.data.service.TseVorgangStatusWriter
import org.example.project.features.tse.domain.provider.TseSignProvider
import org.example.project.features.tse.domain.repository.TseSigningQueueRepository
import org.example.project.features.tse.domain.repository.TseTransactionRepository
import org.example.project.features.tse.findings.TseExplanationRepositoryImpl
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.EngineEigenbelegPdf
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.ClosingDocuments
import org.example.project.testutils.seed.closing.fiscalRows
import org.example.project.testutils.seed.closing.fundFirstShop
import org.example.project.testutils.seed.closing.header
import org.example.project.testutils.seed.closing.headerIds
import org.example.project.testutils.seed.closing.headers
import org.example.project.testutils.seed.closing.kassenbuchServiceOf
import org.example.project.testutils.seed.kassenbuchDocuments
import org.example.project.testutils.seed.kassenbuchTseSigner
import org.example.project.testutils.seed.terminal
import org.example.project.testutils.seed.tseVorgangSigner
import org.example.project.testutils.testTseSigningQueueService
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

@DisplayName("Non-fiscal cash books are never TSE-signed")
@Tag("testdb")
class NonFiscalSigningTest {
    private lateinit var db: TestDbScope

    // === fixture copied verbatim from KassenbuchSignedEntryServiceTest (lines 41-211) ===
    private val DEV = "test-device"

    private lateinit var service: KassenbuchServiceImpl
    private lateinit var shop: ShopInfoRecord
    private lateinit var employee: EmployeeRecord
    private lateinit var emp: String

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()

        // Real TseServiceFactory: with no global TSE config it falls back to DISABLED mode,
        // whose signTransaction returns null (no signing, no FAIL/QUEUE branch). The repo/client
        // collaborators are never touched in DISABLED mode, so noop proxies are safe.
        val tseFactory =
            org.example.project.features.tse.domain.factory.TseServiceFactory(
                tseSignClient = noopProxy(),
                signer = db.seed.tseVorgangSigner(noopProxy(), noopProxy(), noopProxy()),
            )

        service =
            db.seed.kassenbuchServiceOf(
                terminalRepository = db.seed.repository(),
                documents =
                    db.seed.kassenbuchDocuments(
                        pdfGenerationService = fakePdfGenerationService,
                        documentManagementService = fakeDocumentManagementService,
                    ),
                configManager = disabledTseConfigManager,
                signer = db.seed.kassenbuchTseSigner(disabledTseConfigManager, tseFactory, noopProxy()),
            )

        shop = db.seed.shop()
        employee = db.seed.admin()
        emp = employee.id.toString()

        // Terminal so terminalRepository.findByDeviceId(DEV) resolves with a clientId.
        run {
            db.fiscalRows.terminal(
                deviceId = DEV,
                clientId = "client-1",
                terminalBrand = "TestBrand",
                terminalModel = "TestModel",
                terminalSerialNr = "SN-1",
                terminalSwBrand = "SwBrand",
                terminalSwVersion = "1.0",
                isActive = true,
                tseClientRegistered = true,
                registeredAt = currentTimeStamp(),
                lastSeenAt = currentTimeStamp(),
            )
        }
    }

    @AfterEach
    fun teardown() {
        db.close()
    }

    // -------------------------------------------------------------------------
    // Fakes
    // -------------------------------------------------------------------------

    /** Throwing proxy for collaborators that must NOT be called in these tests. */
    private inline fun <reified T : Any> noopProxy(): T {
        @Suppress("UNCHECKED_CAST")
        return Proxy.newProxyInstance(
            T::class.java.classLoader,
            arrayOf(T::class.java),
        ) { _, method, _ ->
            throw NotImplementedError("Stub: ${T::class.simpleName}.${method.name} should not be called in correction tests")
        } as T
    }

    /**
     * Config manager stub: TSE is DISABLED (mode=DISABLED, failureBehavior=QUEUE), which is the
     * scenario these correction tests run under (the real TseServiceFactory's signTransaction
     * returns null → resolver yields DISABLED). Only the two TSE accessors are answered; any other
     * method is a programming error in this harness.
     */
    private val disabledTseConfigManager: org.example.project.core.config.IShopConfigurationManager by lazy {
        @Suppress("UNCHECKED_CAST")
        Proxy.newProxyInstance(
            org.example.project.core.config.IShopConfigurationManager::class.java.classLoader,
            arrayOf(org.example.project.core.config.IShopConfigurationManager::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getTseMode" -> tseMode
                // createEntry reads the shop's Beleg-age limit for its date guard.
                "getKassenbuchMaxBelegAgeDays" -> org.example.project.core.utils.KassenbuchBelegDateRule.DEFAULT_MAX_AGE_DAYS
                "getTseConfig" ->
                    org.example.project.core.domain.dto.tse.TseConfigDto.TseConfig(
                        timeAdminPin = "00000",
                    )
                // The money DTOs now carry the shop currency, so mappers resolve it on these paths.
                "getDefaultCurrency" -> "EUR"
                else -> throw NotImplementedError(
                    "Stub: IShopConfigurationManager.${method.name} should not be called in correction tests",
                )
            }
        } as org.example.project.core.config.IShopConfigurationManager
    }

    /** The mode the stubbed config manager reports; the default (DISABLED) is what most tests here run under. */
    private var tseMode: org.example.project.core.domain.enums.setup.TseMode =
        org.example.project.core.domain.enums.setup.TseMode.DISABLED

    private var docCounter = 0

    private fun newDocumentId(filename: String): Long =
        run {
            ClosingDocuments(db.seed)
                .create(
                    filename = filename,
                    fileType = "INVOICE",
                    filePath = "/tmp/test/${++docCounter}-$filename",
                    fileSize = 1024L,
                    uploadedAt = currentTimeStamp(),
                    uploadedBy = employee.id,
                    contentHash = "hash-$docCounter-$filename",
                    mediaType = "application/pdf",
                ).id
        }

    /** PdfGenerationService fake: the Eigenbeleg render fabricates a file, its record inserts a real `documents` row. */
    private val fakePdfGenerationService: PdfGenerationService by lazy {
        @Suppress("UNCHECKED_CAST")
        Proxy.newProxyInstance(
            PdfGenerationService::class.java.classLoader,
            arrayOf(PdfGenerationService::class.java),
        ) { _, method, args ->
            when (method.name) {
                // The correction renders its Storno-Eigenbeleg outside any transaction, then records its row in one.
                "renderEigenbelegPdf" -> EngineEigenbelegPdf(db.engine).render("storno-eigenbeleg.pdf")
                "recordGeneratedPdf" -> EngineEigenbelegPdf(db.engine).record(args!![0] as GeneratedPdfFile, args[2] as UUID, ::newDocumentId)
                else -> throw NotImplementedError("PdfGenerationService.${method.name} should not be called")
            }
        } as PdfGenerationService
    }

    /** DocumentManagementService fake: copyDocument creates a fresh Document row, returns its id. */
    private val fakeDocumentManagementService: DocumentManagementService by lazy {
        @Suppress("UNCHECKED_CAST")
        Proxy.newProxyInstance(
            DocumentManagementService::class.java.classLoader,
            arrayOf(DocumentManagementService::class.java),
        ) { _, method, _ ->
            if (method.name == "copyDocument") {
                newDocumentId("copied-doc.pdf")
            } else {
                throw NotImplementedError("DocumentManagementService.${method.name} should not be called")
            }
        } as DocumentManagementService
    }

    // === end of copied fixture ===

    private fun tresorId(): Long = run { db.seed.cashBook(shop.shopId, "Tresor", false, "1010").id }

    private fun lastHeader(): KassenbuchHeaderRecord = db.seed.header(db.headerIds().last())

    private fun isFiscal(cashBookId: Long): Boolean = db.seed.read { db.seed.repository<CashBookRecordRepository>().findById(cashBookId) }!!.isFiscal

    private suspend fun expenseIn(
        cashBookId: Long?,
        deviceId: String = DEV,
    ) {
        // F59: the 50.00 expense is paid out of what the book holds (Kassenminus guard). Funded
        // through the repository — unsigned, no terminal — before the expense, which therefore stays
        // the newest header `lastHeader()` reads.
        db.seed.fundFirstShop("50.00", cashBookId)
        val docId = newDocumentId("beleg.pdf")
        service.createEntry(
            employee = emp,
            deviceId = deviceId,
            request =
                KassenbuchDto.CreateKassenbuchEntryRequestDto(
                    entryType = KassenbuchEntryType.CASH_EXPENSE,
                    lines = listOf(KassenbuchDto.EntryLineDto(vatRate = "19", amount = "50.00")),
                    belegtext = "Test-Ausgabe",
                    documentId = docId,
                    cashBookId = cashBookId,
                ),
        )
    }

    @Test
    fun `an entry in a non-fiscal book is never signed`() =
        runBlocking {
            expenseIn(tresorId())

            run {
                val header = lastHeader()
                assertEquals(
                    TseSigningStatus.NOT_APPLICABLE,
                    header.tseSigningStatus,
                    "a Tresor is not an elektronisches Aufzeichnungssystem — §146a does not reach it",
                )
                assertNull(header.tseTransactionId, "no TSE transaction may be attached")
                assertEquals(false, isFiscal(header.cashBookId))
            }
        }

    @Test
    fun `an entry in the fiscal book keeps its pre-cash-book signing outcome`() =
        runBlocking {
            expenseIn(null) // null = the shop's fiscal Ladenkasse

            run {
                val header = lastHeader()
                // This harness runs TseMode.DISABLED and signTransaction returns null, so
                // TseSignOutcome.NoSignature -> TseSigningStatus.DISABLED
                // (TseSigningOutcomeResolver.kt:26-27). Asserting SIGNED here would be wrong.
                assertEquals(TseSigningStatus.DISABLED, header.tseSigningStatus)
                assertNotEquals(TseSigningStatus.NOT_APPLICABLE, header.tseSigningStatus)
                assertEquals(true, isFiscal(header.cashBookId))
            }
        }

    @Test
    fun `the enqueue chokepoint refuses a non-fiscal entry`() =
        runBlocking {
            // Real DB-backed setup: create a genuine Kassenbuch header inside a Tresor via the
            // same createEntry path production uses (Phase 1 only matters here — Phase 2 is
            // already proven skipped by the first test), then attempt a direct enqueue of that
            // header — proving the guard holds even if a future caller writes its own query
            // rather than going through createEntry/createSignedEntry.
            expenseIn(tresorId())
            val headerId = lastHeader().id

            // Construct the REAL TseSigningQueueServiceImpl (not the noop proxy used by
            // `service`), with noop proxies for its own collaborators — the guard must fire
            // before any of them are touched.
            val queueService =
                testTseSigningQueueService(
                    queueRepository = noopProxy<TseSigningQueueRepository>(),
                    tseTransactionRepository = noopProxy<TseTransactionRepository>(),
                    tseSignClient = noopProxy<TseSignProvider>(),
                    transactionAuditService = noopProxy<TransactionAuditService>(),
                    statusWriter = TseVorgangStatusWriter(noopProxy(), noopProxy(), noopProxy(), noopProxy()),
                    tx = db.engine.transactor,
                    kassenbuch = KassenbuchRecordRepositoryImpl(db.engine),
                    lateSigningRepository = noopProxy(),
                    signer = db.seed.tseVorgangSigner(noopProxy(), noopProxy(), noopProxy()),
                    auditRows = noopProxy(),
                    explanations = TseExplanationRepositoryImpl(db.engine, ::currentTimeStamp),
                )

            assertFailsWith<IllegalArgumentException> {
                queueService.enqueue(
                    referenceId = headerId.toString(),
                    entityType = TseEntityType.KASSENBUCH,
                    processType = "AVSonstige",
                    processData = "irrelevant",
                    clientId = "client-1",
                    reason = TseLateSigningReason.TSE_UNAVAILABLE,
                    reasonText = "test",
                )
            }
            Unit
        }

    @Test
    fun `a non-fiscal entry can be created without a signing terminal`() =
        runBlocking {
            // adminApp's exact situation: its synthetic `admin-web-*` device id can never be a
            // registered terminal (requireSigningTerminal refuses it with 403 by design), so
            // resolving one unconditionally locked the console out of Tresor bookings entirely —
            // for a clientId a NOT_APPLICABLE entry never uses.
            expenseIn(tresorId(), deviceId = "admin-web-abc123")

            run {
                val header = lastHeader()
                assertEquals(TseSigningStatus.NOT_APPLICABLE, header.tseSigningStatus)
                assertNull(header.tseTransactionId, "no TSE transaction may be attached")
                assertEquals(false, isFiscal(header.cashBookId))
            }
        }

    @Test
    fun `a FISCAL entry still requires a signing terminal when the TSE is on`() =
        runBlocking {
            // The guard is NARROWED, not removed. cashBookId = null is the shop's fiscal
            // Ladenkasse: it signs, and signing needs a real terminal's clientId. Both of the
            // guard's branches must still fire on that path in NORMAL mode.
            tseMode = org.example.project.core.domain.enums.setup.TseMode.NORMAL
            val admin = assertFailsWith<PosException> { expenseIn(null, deviceId = "admin-web-abc123") }
            assertEquals(PosErrorCode.AUTH_FORBIDDEN, admin.code)

            val unregistered = assertFailsWith<PosException> { expenseIn(null, deviceId = "no-such-terminal") }
            assertEquals(PosErrorCode.CARD_TERMINAL_NOT_FOUND, unregistered.code)

            // Trailing Unit: JUnit5 silently SKIPS an expression-bodied @Test returning non-void.
            Unit
        }

    @Test
    fun `with the TSE disabled a FISCAL entry needs no terminal, and nothing is signed or queued`() =
        runBlocking {
            // Nothing is signed when disabled, so the adminApp (admin-web-*) and an unknown device
            // may book a manual Kassenbuch entry. The signing queue is a throwing proxy: any enqueue
            // from the placeholder client id would fail this test.
            expenseIn(null, deviceId = "admin-web-abc123")
            expenseIn(null, deviceId = "no-such-terminal")

            run {
                val header = lastHeader()
                assertEquals(TseSigningStatus.DISABLED, header.tseSigningStatus)
                assertNull(header.tseTransactionId)
                assertEquals(true, isFiscal(header.cashBookId))
            }
            Unit
        }

    /**
     * Correcting a non-fiscal entry keeps BOTH legs in that book.
     *
     * The reversal request is built inside `createCorrection`, and it used to omit `cashBookId`.
     * `createSignedEntry` reads a null book as "the shop's fiscal Ladenkasse", so correcting a
     * Tresor entry booked its `CORRECTION_IN` into the FISCAL book while the original stayed
     * un-reversed in the Tresor: both books wrong, and a phantom credit in the one that feeds
     * DSFinV-K. Measured on restored production data before the fix — Tresor was debited twice and
     * never credited back, Ladenkasse gained 15.00 out of nowhere.
     *
     * `correctedEntry.cashBookId` is deliberately **null** here: that is what a caller who does not
     * think about books sends, and it must still land in the original's book rather than default to
     * the fiscal one. The assertion is on every header that exists afterwards, not just the two the
     * call returns, so a leg escaping into another book cannot hide.
     */
    @Test
    fun `correcting a non-fiscal entry keeps both legs out of the fiscal book`() =
        runBlocking {
            val tresor = tresorId()
            expenseIn(tresor)
            val originalId = lastHeader().id

            service.createCorrection(
                employeeId = emp,
                deviceId = DEV,
                headerId = originalId,
                request =
                    KassenbuchDto.CorrectEntryRequestDto(
                        reason = "Betrag falsch erfasst",
                        correctedEntry =
                            KassenbuchDto.CreateKassenbuchEntryRequestDto(
                                entryType = KassenbuchEntryType.CASH_EXPENSE,
                                lines = listOf(KassenbuchDto.EntryLineDto(vatRate = "19", amount = "42.00")),
                                belegtext = "Test-Ausgabe korrigiert",
                                cashBookId = null,
                            ),
                    ),
            )

            val booksOfEveryHeader =
                run {
                    db.headers().map { it.belegNr to it.cashBookId }
                }

            assertEquals(
                4,
                booksOfEveryHeader.size,
                // F59: plus expenseIn's funding deposit, which sits in the Tresor too.
                "expected the funding deposit, the original, its reversal and the corrected re-entry: $booksOfEveryHeader",
            )
            assertEquals(
                emptyList(),
                booksOfEveryHeader.filter { (_, bookId) -> bookId != tresor },
                "every leg of a non-fiscal correction must stay in that book, but these did not",
            )
        }
}
