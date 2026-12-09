package org.example.project.features.kassenbuch

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.enums.kassenbuch.CorrectionRole
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.kassenbuch.KassenbuchLineKind
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.features.document.domain.models.GeneratedPdfFile
import org.example.project.features.document.domain.service.DocumentManagementService
import org.example.project.features.document.domain.service.PdfGenerationService
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.kassenbuch.data.repository.KassenbuchRecordRepositoryImpl
import org.example.project.features.kassenbuch.data.service.KassenbuchServiceImpl
import org.example.project.features.setup.domain.models.ShopInfoRecord
import org.example.project.features.tse.CancellingTseSignProvider
import org.example.project.features.tse.ScriptedTseSignProvider
import org.example.project.features.tse.data.repository.TseTransactionRepositoryImpl
import org.example.project.features.tse.domain.factory.TseServiceFactory
import org.example.project.infrastructure.di.httpClientModule
import org.example.project.infrastructure.di.reposModuleOn
import org.example.project.infrastructure.di.serializationModule
import org.example.project.infrastructure.di.servicesModule
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.EngineEigenbelegPdf
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.ClosingDocuments
import org.example.project.testutils.seed.closing.fiscalRows
import org.example.project.testutils.seed.closing.fundFirstShop
import org.example.project.testutils.seed.closing.header
import org.example.project.testutils.seed.closing.headerIds
import org.example.project.testutils.seed.closing.kassenbuchServiceOf
import org.example.project.testutils.seed.closing.linesOf
import org.example.project.testutils.seed.closing.linkDocument
import org.example.project.testutils.seed.kassenbuchDocuments
import org.example.project.testutils.seed.kassenbuchEntry
import org.example.project.testutils.seed.kassenbuchTseSigner
import org.example.project.testutils.seed.terminal
import org.example.project.testutils.seed.tseVorgangSigner
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import java.lang.reflect.Proxy
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@DisplayName("KassenbuchServiceImpl signed-entry and correction-guard behavior")
@Tag("testdb")
class KassenbuchSignedEntryServiceTest {
    private lateinit var db: TestDbScope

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
                "getTseMode" -> org.example.project.core.domain.enums.setup.TseMode.DISABLED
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

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun correctedEntryRequest(gross: String = "90.0") =
        KassenbuchDto.CreateKassenbuchEntryRequestDto(
            entryType = KassenbuchEntryType.CASH_SALE,
            lines = listOf(KassenbuchDto.EntryLineDto(vatRate = "19", amount = gross)),
            belegtext = "Corrected entry",
            documentId = null,
        )

    // -------------------------------------------------------------------------
    // Tests
    // -------------------------------------------------------------------------

    @Test
    fun `a cancelled caller after signing still links the entry`() {
        runBlocking {
            service.createEntry(
                employee = emp,
                deviceId = DEV,
                request = correctedEntryRequest("12.50").copy(documentId = newDocumentId("cancelled-signing.pdf")),
            )
        }
        val headerId =
            run {
                db.headerIds().last()
            }
        // TseServiceFactory reads the process-global ShopConfigurationManager, whose setter persists through Koin;
        // both are restored in the finally below.
        GlobalContext.getOrNull()?.let { GlobalContext.stopKoin() }
        startKoin { modules(serializationModule, httpClientModule, reposModuleOn { db.engine }, servicesModule) }
        runBlocking {
            ShopConfigurationManager.setTseConfig(
                org.example.project.core.domain.dto.tse.TseConfigDto
                    .TseConfig(mode = TseMode.NORMAL, timeAdminPin = "12345"),
            )
        }
        try {
            val device = ScriptedTseSignProvider(mode = "SIMULATION")
            val cancelling = CancellingTseSignProvider(device, "quickSign")
            val signer =
                db.seed.kassenbuchTseSigner(
                    configManager = ShopConfigurationManager,
                    tseServiceFactory =
                        TseServiceFactory(
                            cancelling,
                            db.seed.tseVorgangSigner(cancelling, TseTransactionRepositoryImpl(db.engine), noopProxy()),
                        ),
                    tseSigningQueueService = noopProxy(),
                )

            runBlocking { launch { runCatching { signer.sign(headerId, "1", "Kassenbeleg-V1-data", "Kassenbeleg-V1", "client-1") } }.join() }

            assertEquals(listOf("quickSign"), device.calls)
            run {
                val header = db.seed.header(headerId)
                assertNotNull(header.tseTransactionId, "the signature the device gave is linked even though the caller was cancelled")
                assertEquals(TseSigningStatus.SIGNED, header.tseSigningStatus)
            }
        } finally {
            runBlocking {
                ShopConfigurationManager.setTseConfig(
                    org.example.project.core.domain.dto.tse.TseConfigDto
                        .TseConfig(mode = TseMode.DISABLED, timeAdminPin = "12345"),
                )
            }
            GlobalContext.stopKoin()
        }
    }

    @Test
    fun `signed expense entry stores cash-flow signs, kinds, and canonical rates`() =
        runBlocking {
            // Round-7 D1: this fixture used to use GUTSCHEIN lines here. `getGvTyp`'s per-line
            // override is gated on the header GV_TYP being „Umsatz", so a GUTSCHEIN line inside a
            // Barausgabe was never a voucher redemption in the export — it was part of the
            // `Auszahlung`, and the kind carried no fiscal meaning at all. That combination is now
            // rejected at creation (see [gutscheinLineIsRejectedOutsideAnUmsatzVorgang]). PFAND is the
            // kind that IS meaningful on a supplier invoice (deposit on crates/bottles) and exercises
            // the same sign-correction and canonicalization paths.
            // F59: a 30.56 Barausgabe needs that much in the Ladenkasse (Kassenminus guard). The
            // deposit is booked first, so the expense is still the newest header asserted below.
            db.seed.fundFirstShop("30.56")
            val docId = newDocumentId("metro.pdf")
            service.createEntry(
                employee = emp,
                deviceId = DEV,
                request =
                    KassenbuchDto.CreateKassenbuchEntryRequestDto(
                        entryType = KassenbuchEntryType.CASH_EXPENSE,
                        lines =
                            listOf(
                                KassenbuchDto.EntryLineDto(vatRate = "19,00", amount = "23.78", belegtext = "Waren 19%"),
                                KassenbuchDto.EntryLineDto(vatRate = "7", amount = "131.78"),
                                KassenbuchDto.EntryLineDto(kind = KassenbuchLineKind.PFAND, vatRate = "19", amount = "-19.11"),
                                KassenbuchDto.EntryLineDto(kind = KassenbuchLineKind.PFAND, vatRate = "7", amount = "-105.89"),
                            ),
                        belegtext = "Metro Wareneinkauf",
                        documentId = docId,
                    ),
            )
            run {
                val header = db.seed.header(db.headerIds().last())
                assertEquals(0, java.math.BigDecimal("-30.56").compareTo(header.totalAmount))
                val lines = db.seed.linesOf(header.id)
                assertEquals(
                    listOf("-23.78", "-131.78", "19.11", "105.89"),
                    lines.map { it.vorzBetrag.toPlainString() },
                )
                assertEquals("19", lines[0].ustSatz) // canonicalized from "19,00"
                assertEquals(
                    listOf(
                        KassenbuchLineKind.STANDARD,
                        KassenbuchLineKind.STANDARD,
                        KassenbuchLineKind.PFAND,
                        KassenbuchLineKind.PFAND,
                    ),
                    lines.map { it.kind },
                )
            }
        }

    @Test
    fun `gutschein line is rejected outside an Umsatz Vorgang (round-7 D1)`() =
        runBlocking {
            // The shared tax classifier is TOTAL — a GUTSCHEIN line inside a Barausgabe resolves to
            // the `Auszahlung` rule (declared rate) with no special-casing, because an undefined cell
            // on a SIGNING path is strictly worse than a determinate one. But the combination is
            // meaningless: Anhang I has no voucher-inside-payout example and Anhang C p. 54/55 defines
            // the Gutschein GV_TYPs as customer-facing. So the classifier stays total AND the cell is
            // made unreachable here (CLAUDE.md rule 8: guard at both levels; the client filters the
            // VAT/kind controls by entry type).
            val docId = newDocumentId("voucher-in-expense.pdf")
            val e =
                assertFailsWith<PosException> {
                    service.createEntry(
                        employee = emp,
                        deviceId = DEV,
                        request =
                            KassenbuchDto.CreateKassenbuchEntryRequestDto(
                                entryType = KassenbuchEntryType.CASH_EXPENSE,
                                lines =
                                    listOf(
                                        KassenbuchDto.EntryLineDto(vatRate = "19", amount = "100.0"),
                                        KassenbuchDto.EntryLineDto(
                                            kind = KassenbuchLineKind.GUTSCHEIN,
                                            vatRate = "19",
                                            amount = "-20.0",
                                        ),
                                    ),
                                belegtext = "Barausgabe mit Gutschein",
                                documentId = docId,
                            ),
                    )
                }
            assertTrue(e.message!!.contains("Gutschein"), "got: ${e.message}")

            // …and it is still accepted on the Umsatz family, where it IS a redemption.
            service.createEntry(
                employee = emp,
                deviceId = DEV,
                request =
                    KassenbuchDto.CreateKassenbuchEntryRequestDto(
                        entryType = KassenbuchEntryType.CASH_SALE,
                        lines =
                            listOf(
                                KassenbuchDto.EntryLineDto(vatRate = "19", amount = "100.0"),
                                KassenbuchDto.EntryLineDto(
                                    kind = KassenbuchLineKind.GUTSCHEIN,
                                    vatRate = "19",
                                    amount = "-20.0",
                                ),
                            ),
                        belegtext = "Verkauf mit Gutschein",
                        documentId = newDocumentId("voucher-in-sale.pdf"),
                    ),
            )
            Unit
        }

    @Test
    fun `correction round-trip preserves kinds and flips cash-flow signs via opposite entry type`() =
        runBlocking {
            // income entry with a negative Gutschein line
            val docId = newDocumentId("sale.pdf")
            service.createEntry(
                employee = emp,
                deviceId = DEV,
                request =
                    KassenbuchDto.CreateKassenbuchEntryRequestDto(
                        entryType = KassenbuchEntryType.CASH_SALE,
                        lines =
                            listOf(
                                KassenbuchDto.EntryLineDto(vatRate = "19", amount = "100.0"),
                                KassenbuchDto.EntryLineDto(kind = KassenbuchLineKind.GUTSCHEIN, vatRate = "19", amount = "-20.0"),
                            ),
                        belegtext = "Verkauf",
                        documentId = docId,
                    ),
            )
            val originalId =
                run {
                    db.headerIds().last()
                }

            service.createCorrection(
                employeeId = emp,
                deviceId = DEV,
                headerId = originalId,
                request =
                    KassenbuchDto.CorrectEntryRequestDto(
                        reason = "typo",
                        correctedEntry =
                            KassenbuchDto.CreateKassenbuchEntryRequestDto(
                                entryType = KassenbuchEntryType.CASH_SALE,
                                lines = listOf(KassenbuchDto.EntryLineDto(vatRate = "19", amount = "90.0")),
                                belegtext = "Verkauf korrigiert",
                                documentId = null,
                            ),
                    ),
            )

            run {
                val records = KassenbuchRecordRepositoryImpl(db.engine)
                val reversal =
                    records
                        .correctionsOf(originalId)
                        .first { it.correctionRole == CorrectionRole.REVERSAL }
                assertEquals(KassenbuchEntryType.CORRECTION_OUT, reversal.entryType)
                val lines = records.linesOf(listOf(reversal.id)).getValue(reversal.id).sortedBy { it.lineNumber }
                // cash-flow signs inverted line-by-line: +100/-20 -> -100/+20
                assertEquals(listOf("-100.00", "20.00"), lines.map { it.vorzBetrag.toPlainString() })
                assertEquals(
                    listOf(KassenbuchLineKind.STANDARD, KassenbuchLineKind.GUTSCHEIN),
                    lines.map { it.kind },
                )
            }
        }

    @Test
    fun `entries with NON_CASH_PAYMENT lines cannot be corrected and no Eigenbeleg is persisted`() =
        runBlocking {
            val docId = newDocumentId("zbon.pdf")
            val headerId =
                run {
                    val header =
                        db.seed.kassenbuchEntry(
                            shopId = shop.shopId,
                            employeeId = employee.id,
                            headerData =
                                KassenbuchDto.KassenbuchData(
                                    entryType = KassenbuchEntryType.CASH_SALE,
                                    belegNr = "2026-07-0400",
                                    vorzBetrag = "80.0",
                                    belegDatum = "08.07.2026",
                                    belegtext = "ZBon Nr. 5",
                                ),
                            lineItemsData =
                                listOf(
                                    KassenbuchDto.LineItemData(vorzBetrag = "100.0", ustSatz = "19"),
                                    KassenbuchDto.LineItemData(vorzBetrag = "-20.0", kind = KassenbuchLineKind.NON_CASH_PAYMENT),
                                ),
                        )
                    db.seed.linkDocument(header, docId)
                    header
                }
            val documentsBefore = db.sql.long("SELECT count(*) FROM documents")

            val ex =
                assertFailsWith<PosException> {
                    service.createCorrection(
                        employeeId = emp,
                        deviceId = DEV,
                        headerId = headerId,
                        request =
                            KassenbuchDto.CorrectEntryRequestDto(
                                reason = "should fail",
                                correctedEntry = correctedEntryRequest(),
                            ),
                    )
                }
            assertTrue(ex.message!!.contains("cannot be corrected"))
            assertEquals(documentsBefore, db.sql.long("SELECT count(*) FROM documents"), "no Storno-Eigenbeleg persisted")
            Unit
        }

    @Test
    fun `all-cash Z-Bon aggregate (no non-cash lines) cannot be corrected`() =
        runBlocking {
            val docId = newDocumentId("agg.pdf")
            val headerId =
                run {
                    val header =
                        db.seed.kassenbuchEntry(
                            shopId = shop.shopId,
                            employeeId = employee.id,
                            headerData =
                                KassenbuchDto.KassenbuchData(
                                    entryType = KassenbuchEntryType.CASH_SALE,
                                    belegNr = "2026-07-0500",
                                    vorzBetrag = "100.0",
                                    belegDatum = "09.07.2026",
                                    belegtext = "ZBon Nr. 7",
                                    isZbonAggregate = true,
                                ),
                            // all-cash day: only a STANDARD line, NO NON_CASH_PAYMENT line
                            lineItemsData = listOf(KassenbuchDto.LineItemData(vorzBetrag = "100.0", ustSatz = "19")),
                        )
                    db.seed.linkDocument(header, docId)
                    header
                }
            val documentsBefore = db.sql.long("SELECT count(*) FROM documents")

            val ex =
                assertFailsWith<PosException> {
                    service.createCorrection(
                        employeeId = emp,
                        deviceId = DEV,
                        headerId = headerId,
                        request =
                            KassenbuchDto.CorrectEntryRequestDto(
                                reason = "should fail",
                                correctedEntry = correctedEntryRequest(),
                            ),
                    )
                }
            assertEquals(HttpStatusCode.UnprocessableEntity, ex.httpStatus)
            assertTrue(ex.message!!.contains("Z-Bon aggregate"))
            assertEquals(documentsBefore, db.sql.long("SELECT count(*) FROM documents"), "no Eigenbeleg persisted")
            Unit
        }

    @Test
    fun `getRecentEntries returns the most recently created entries first`() =
        runBlocking {
            val firstDocId = newDocumentId("first.pdf")
            val secondDocId = newDocumentId("second.pdf")

            service.createEntry(
                employee = emp,
                deviceId = DEV,
                request =
                    KassenbuchDto.CreateKassenbuchEntryRequestDto(
                        entryType = KassenbuchEntryType.CASH_SALE,
                        lines = listOf(KassenbuchDto.EntryLineDto(vatRate = "19", amount = "50.0")),
                        belegtext = "First entry",
                        documentId = firstDocId,
                    ),
            )

            service.createEntry(
                employee = emp,
                deviceId = DEV,
                request =
                    KassenbuchDto.CreateKassenbuchEntryRequestDto(
                        entryType = KassenbuchEntryType.CASH_SALE,
                        lines = listOf(KassenbuchDto.EntryLineDto(vatRate = "19", amount = "75.0")),
                        belegtext = "Second entry",
                        documentId = secondDocId,
                    ),
            )

            val result = service.getRecentEntries(2)

            assertEquals(2, result.size)
            assertEquals("Second entry", result.first().belegtext)
            assertEquals("First entry", result.last().belegtext)
        }
}
