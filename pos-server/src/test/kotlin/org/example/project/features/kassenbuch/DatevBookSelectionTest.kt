package org.example.project.features.kassenbuch

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.kassenbuch.CashBookDto
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.features.document.domain.models.GeneratedPdfFile
import org.example.project.features.document.domain.service.PdfGenerationService
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.kassenbuch.data.service.CashBookTransferServiceImpl
import org.example.project.features.kassenbuch.data.service.SplitTransferWarnings
import org.example.project.features.setup.domain.models.ShopInfoRecord
import org.example.project.features.tse.domain.service.TseSigningQueueService
import org.example.project.testutils.seed.EngineEigenbelegPdf
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.cashBookTransferService
import org.example.project.testutils.seed.closing.documentRow
import org.example.project.testutils.seed.closing.fiscalRows
import org.example.project.testutils.seed.closing.kassenbuchExportViews
import org.example.project.testutils.seed.kassenbuchDocuments
import org.example.project.testutils.seed.kassenbuchEntry
import org.example.project.testutils.seed.kassenbuchTseSigner
import org.example.project.testutils.seed.nextBelegNr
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
import kotlin.test.assertTrue

/**
 * Task 25: optional cash-book selection for the DATEV exports.
 *
 * [KassenbuchExportSource][org.example.project.features.kassenbuch.data.service.KassenbuchExportSource]
 * is the single place that applies the `cashBookIds` filter, and
 * [SplitTransferWarnings] is the single place that detects a Geldtransit whose counterpart leg
 * was excluded by a partial selection — both are exercised directly here rather than through the
 * full `DatevXmlExportServiceImpl`/`DatevBuchungsstapelExportServiceImpl` pipeline.
 *
 * That pipeline's `generate()` calls the KOIN-backed `ShopConfigurationManager` singleton
 * (consultant/client numbers, export path) directly — see [DatevXmlLedgerAccountMappingTest],
 * the only other test that touches these services, which likewise stops at a pure mapping method
 * rather than constructing the full `export()` flow. Testing the filter and the warning helper at
 * their actual source is not a narrowed substitute for that: it is where Task 25's logic lives,
 * per the design note "the filter belongs in ONE place" and "one small helper... both export
 * services call".
 */
@DisplayName("DATEV exports can be scoped to a subset of cash books")
@Tag("testdb")
class DatevBookSelectionTest {
    private val DEV = "test-device"

    // A range wide enough to always contain "now" (createdAt is stamped at insert time via
    // currentTimeStamp(), not derived from belegDatum — see KassenbuchExportSource's own
    // comment), so the test is not tied to the date it happens to run on.
    private val wideStart = "2020-01-01"
    private val wideEnd = "2035-12-31"

    private lateinit var db: TestDbScope
    private lateinit var shop: ShopInfoRecord
    private lateinit var employee: EmployeeRecord
    private lateinit var emp: String

    private lateinit var transferService: CashBookTransferServiceImpl

    private var kasseId: Long = 0
    private var tresorId: Long = 0

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()

        val tseFactory =
            org.example.project.features.tse.domain.factory.TseServiceFactory(
                tseSignClient = noopProxy(),
                signer = db.seed.tseVorgangSigner(noopProxy(), noopProxy(), noopProxy()),
            )

        transferService =
            db.seed.cashBookTransferService(
                configManager = disabledTseConfigManager,
                terminalRepository = db.seed.repository(),
                documents = db.seed.kassenbuchDocuments(pdfGenerationService = fakePdfGenerationService),
                tseSigner =
                    db.seed.kassenbuchTseSigner(
                        configManager = disabledTseConfigManager,
                        tseServiceFactory = tseFactory,
                        tseSigningQueueService = noopProxy<TseSigningQueueService>(),
                    ),
            )

        shop = db.seed.shop()
        employee = db.seed.admin()
        emp = employee.id.toString()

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

        run {
            kasseId = db.seed.fiscalBook(shop.shopId).id
            tresorId = db.seed.cashBook(shop.shopId, "Tresor", isFiscal = false, datevAccount = "1010").id
        }
    }

    @AfterEach
    fun teardown() {
        db.close()
    }

    // -------------------------------------------------------------------------
    // Fakes — copied from CashBookTransferTest, the only other suite that builds
    // CashBookTransferServiceImpl from scratch.
    // -------------------------------------------------------------------------

    private inline fun <reified T : Any> noopProxy(): T {
        @Suppress("UNCHECKED_CAST")
        return Proxy.newProxyInstance(
            T::class.java.classLoader,
            arrayOf(T::class.java),
        ) { _, method, _ ->
            throw NotImplementedError("Stub: ${T::class.simpleName}.${method.name} should not be called in book-selection tests")
        } as T
    }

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
                "getDefaultCurrency" -> "EUR"
                else -> throw NotImplementedError(
                    "Stub: IShopConfigurationManager.${method.name} should not be called in book-selection tests",
                )
            }
        } as org.example.project.core.config.IShopConfigurationManager
    }

    private var docCounter = 0

    private fun newDocumentId(filename: String): Long =
        db.seed.documentRow(filename, "/tmp/test/${++docCounter}-$filename", "hash-$docCounter-$filename", employee.id)

    private val fakePdfGenerationService: PdfGenerationService by lazy {
        @Suppress("UNCHECKED_CAST")
        Proxy.newProxyInstance(
            PdfGenerationService::class.java.classLoader,
            arrayOf(PdfGenerationService::class.java),
        ) { _, method, args ->
            when (method.name) {
                // A transfer renders its Eigenbelege outside any transaction, then records their rows in the legs'
                // transaction (fiscal slice 4, lead ruling 1).
                "renderEigenbelegPdf" -> EngineEigenbelegPdf(db.engine).render("book-selection-eigenbeleg.pdf")
                "recordGeneratedPdf" -> EngineEigenbelegPdf(db.engine).record(args!![0] as GeneratedPdfFile, args[2] as UUID, ::newDocumentId)
                else -> throw NotImplementedError("PdfGenerationService.${method.name} should not be called")
            }
        } as PdfGenerationService
    }

    // === end of copied fixture ===

    private fun seedEntry(
        cashBookId: Long,
        amount: String = "50.00",
    ) {
        run {
            db.seed.kassenbuchEntry(
                shopId = shop.shopId,
                employeeId = employee.id,
                headerData =
                    KassenbuchDto.KassenbuchData(
                        entryType = KassenbuchEntryType.CASH_DEPOSIT,
                        belegNr = db.seed.nextBelegNr(shop.shopId, cashBookId),
                        vorzBetrag = amount,
                        belegDatum = "19.07.2026",
                        belegtext = "Book-selection fixture entry",
                        cashBookId = cashBookId,
                    ),
                lineItemsData = listOf(KassenbuchDto.LineItemData(vorzBetrag = amount)),
            )
        }
    }

    /** Seed the Ladenkasse so a transfer out of it has something to move. */
    private fun seedKasseBalance(amount: String) = seedEntry(kasseId, amount)

    private suspend fun transfer(amount: String = "300.00") =
        transferService.createTransfer(
            employeeId = emp,
            deviceId = DEV,
            request =
                CashBookDto.CreateTransferRequestDto(
                    fromBookId = kasseId,
                    toBookId = tresorId,
                    amount = amount,
                    belegDatum = "19.07.2026",
                    note = "Tageseinnahme",
                ),
        )

    @Test
    fun `the default export covers all books`() {
        seedEntry(kasseId)
        seedEntry(tresorId)

        run {
            val headers = db.seed.kassenbuchExportViews(shop.shopId, wideStart, wideEnd)
            assertTrue(headers.any { it.cashBook.id == kasseId }, "Ladenkasse entry must be present")
            assertTrue(headers.any { it.cashBook.id == tresorId }, "Tresor entry must be present")
        }
    }

    @Test
    fun `cashBookIds filters to the selected books`() {
        seedEntry(kasseId)
        seedEntry(tresorId)

        run {
            val headers = db.seed.kassenbuchExportViews(shop.shopId, wideStart, wideEnd, cashBookIds = listOf(tresorId))
            assertTrue(headers.isNotEmpty(), "the Tresor entry must be present")
            assertTrue(
                headers.all { it.cashBook.id == tresorId },
                "no Ladenkasse row may leak through a Tresor-only selection",
            )
        }
    }

    @Test
    fun `a partial selection that splits a transfer pair is reported`() =
        runBlocking {
            seedKasseBalance("2000.00")
            transfer()

            run {
                val kasseOnly = db.seed.kassenbuchExportViews(shop.shopId, wideStart, wideEnd, cashBookIds = listOf(kasseId)).map { it.header }
                // If the cashBookIds filter regressed to "ignore the argument", both transfer legs
                // (and the seed deposit) would come back and this would fail: exactly one of the
                // two transfer legs must survive a Ladenkasse-only selection.
                val transferLegsInSelection = kasseOnly.filter { it.transferId != null }
                assertEquals(1, transferLegsInSelection.size, "only the Ladenkasse leg of the transfer should be in range")

                val warnings = SplitTransferWarnings.detect(kasseOnly)
                // If the warning helper regressed (removed, or its transferId grouping broken),
                // this would come back empty and the test would fail here.
                assertTrue(warnings.isNotEmpty(), "a split transfer must be reported")
                assertTrue(
                    warnings.any { it.contains("1460") },
                    "the warning must name the DATEV transit account 1460, was: $warnings",
                )
            }
            Unit
        }

    @Test
    fun `a selection containing both legs produces no warning`() =
        runBlocking {
            seedKasseBalance("2000.00")
            transfer()

            run {
                val bothBooks =
                    db.seed.kassenbuchExportViews(shop.shopId, wideStart, wideEnd, cashBookIds = listOf(kasseId, tresorId)).map { it.header }
                val transferLegsInSelection = bothBooks.filter { it.transferId != null }
                assertEquals(2, transferLegsInSelection.size, "both transfer legs must be in range")

                val warnings = SplitTransferWarnings.detect(bothBooks)
                // If the helper degenerated to "always warn when any transfer is present" rather
                // than counting legs actually present, this would come back non-empty and the
                // test would fail.
                assertTrue(warnings.isEmpty(), "both legs present — nothing should be flagged, was: $warnings")
            }
            Unit
        }
}
