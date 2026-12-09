package org.example.project.features.kassenbuch

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.enums.kassenbuch.CorrectionRole
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.features.document.domain.models.GeneratedPdfFile
import org.example.project.features.document.domain.service.DocumentManagementService
import org.example.project.features.document.domain.service.PdfGenerationService
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.kassenbuch.data.repository.KassenbuchRecordRepositoryImpl
import org.example.project.features.kassenbuch.data.service.KassenbuchServiceImpl
import org.example.project.features.setup.domain.models.ShopInfoRecord
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.EngineEigenbelegPdf
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.documentRow
import org.example.project.testutils.seed.closing.fiscalRows
import org.example.project.testutils.seed.closing.kassenbuchServiceOf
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
import java.lang.reflect.Proxy
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@DisplayName("KassenbuchServiceImpl.createCorrection")
@Tag("testdb")
class KassenbuchCorrectionServiceTest {
    private val DEV = "test-device"

    private lateinit var service: KassenbuchServiceImpl
    private lateinit var db: TestDbScope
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
        db.seed.documentRow(filename, "/tmp/test/${++docCounter}-$filename", "hash-$docCounter-$filename", employee.id)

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

    private var belegCounter = 0

    @Suppress("DefaultLocale")
    private fun seedOriginal(gross: String = "100.0"): Long {
        val docId = newDocumentId("original.pdf")
        val belegNr = "2026-06-${String.format("%04d", ++belegCounter)}"
        val headerId =
            run {
                val header =
                    db.seed.kassenbuchEntry(
                        shopId = shop.shopId,
                        employeeId = employee.id,
                        headerData =
                            KassenbuchDto.KassenbuchData(
                                entryType = KassenbuchEntryType.CASH_SALE,
                                belegNr = belegNr,
                                vorzBetrag = gross,
                                belegDatum = "24.06.2026",
                                belegtext = "Original entry",
                            ),
                        lineItemsData = listOf(KassenbuchDto.LineItemData(vorzBetrag = gross, ustSatz = "19")),
                    )
                db.seed.linkDocument(header, docId)
                header
            }
        return headerId
    }

    private fun correctedEntryRequest(gross: String = "90.0") =
        KassenbuchDto.CreateKassenbuchEntryRequestDto(
            entryType = KassenbuchEntryType.CASH_SALE,
            lines = listOf(KassenbuchDto.EntryLineDto(vatRate = "19", amount = gross)),
            belegtext = "Corrected entry",
            documentId = null,
        )

    private fun correctionRequest(reason: String) =
        KassenbuchDto.CorrectEntryRequestDto(
            reason = reason,
            correctedEntry = correctedEntryRequest(),
        )

    // -------------------------------------------------------------------------
    // Tests
    // -------------------------------------------------------------------------

    @Test
    fun `correction reverses original and re-books corrected, original untouched`() =
        runBlocking {
            val originalId = seedOriginal(gross = "100.0")

            val detail =
                service.createCorrection(
                    employeeId = emp,
                    deviceId = DEV,
                    headerId = originalId,
                    request =
                        KassenbuchDto.CorrectEntryRequestDto(
                            reason = "Wrong amount",
                            correctedEntry = correctedEntryRequest(gross = "90.0"),
                        ),
                )

            // Returned detail is the corrected RE_ENTRY, linked back to the original.
            assertEquals(originalId, detail.correctsHeaderId)
            assertEquals(CorrectionRole.RE_ENTRY, detail.correctionRole)

            run {
                val corrections = KassenbuchRecordRepositoryImpl(db.engine).correctionsOf(originalId)
                assertEquals(2, corrections.size)
                assertEquals(
                    setOf(CorrectionRole.REVERSAL, CorrectionRole.RE_ENTRY),
                    corrections.mapNotNull { it.correctionRole }.toSet(),
                )

                // Original is unchanged: still a normal entry with no correction role.
                val reloaded = KassenbuchRecordRepositoryImpl(db.engine).findHeader(originalId)
                assertNotNull(reloaded)
                assertNull(reloaded.correctionRole)

                // Regression: TSE is DISABLED here, so signing must NOT mark entries SIGNED.
                // The resolver yields DISABLED for a null signature — the live-bug fix.
                val reEntry = checkNotNull(KassenbuchRecordRepositoryImpl(db.engine).findHeader(detail.headerId))
                assertEquals(TseSigningStatus.DISABLED, reEntry.tseSigningStatus)
                corrections.forEach {
                    assertEquals(TseSigningStatus.DISABLED, it.tseSigningStatus)
                }
            }

            // The detail view surfaces alreadyReversed so the client can disable re-correction.
            val originalDetail = service.getGroupedEntryDetail(originalId)
            assertTrue(originalDetail.alreadyReversed)
            assertNull(originalDetail.correctionRole)
            assertFalse(detail.alreadyReversed)
        }

    @Test
    fun `double correction is rejected`() =
        runBlocking {
            val originalId = seedOriginal(gross = "100.0")
            service.createCorrection(emp, DEV, originalId, correctionRequest("first"))
            assertFailsWith<PosException> {
                service.createCorrection(emp, DEV, originalId, correctionRequest("second"))
            }
            Unit
        }

    @Test
    fun `blank reason is rejected`() =
        runBlocking {
            val originalId = seedOriginal(gross = "100.0")
            assertFailsWith<PosException> {
                service.createCorrection(emp, DEV, originalId, correctionRequest(""))
            }
            Unit
        }

    @Test
    fun `cannot unlink or replace document on a correction entry`() =
        runBlocking {
            val originalId = seedOriginal(gross = "100.0")
            // The returned detail is the corrected RE_ENTRY (a correction entry).
            val reEntryId =
                service
                    .createCorrection(
                        emp,
                        DEV,
                        originalId,
                        KassenbuchDto.CorrectEntryRequestDto(
                            reason = "Wrong amount",
                            correctedEntry = correctedEntryRequest(gross = "90.0"),
                        ),
                    ).headerId

            // The correctionRole guard fires before any repository call, so the dummy doc id is unused.
            assertFailsWith<PosException> { service.replaceDocument(emp, DEV, reEntryId, 999L) }
            assertFailsWith<PosException> { service.unlinkDocument(emp, DEV, reEntryId) }
            Unit
        }

    @Test
    fun `corrected re-entry can be corrected again (chain) but a Storno cannot`() =
        runBlocking {
            val originalId = seedOriginal(gross = "100.0")
            val reEntryId =
                service
                    .createCorrection(
                        emp,
                        DEV,
                        originalId,
                        KassenbuchDto.CorrectEntryRequestDto(
                            reason = "first",
                            correctedEntry = correctedEntryRequest(gross = "90.0"),
                        ),
                    ).headerId
            val reversalId =
                run {
                    KassenbuchRecordRepositoryImpl(db.engine)
                        .correctionsOf(originalId)
                        .first { it.correctionRole == CorrectionRole.REVERSAL }
                        .id
                }

            // Correcting the RE_ENTRY chains another Storno + re-entry referencing the re-entry.
            val chained =
                service.createCorrection(
                    emp,
                    DEV,
                    reEntryId,
                    KassenbuchDto.CorrectEntryRequestDto(
                        reason = "second",
                        correctedEntry = correctedEntryRequest(gross = "95.0"),
                    ),
                )
            assertEquals(reEntryId, chained.correctsHeaderId)
            assertEquals(CorrectionRole.RE_ENTRY, chained.correctionRole)
            run {
                assertTrue(KassenbuchRecordRepositoryImpl(db.engine).hasReversal(reEntryId))
                assertEquals(2, KassenbuchRecordRepositoryImpl(db.engine).correctionsOf(reEntryId).size)
            }

            // A pure Storno (REVERSAL) can never be corrected.
            assertFailsWith<PosException> {
                service.createCorrection(emp, DEV, reversalId, correctionRequest("nope"))
            }
            Unit
        }
}
