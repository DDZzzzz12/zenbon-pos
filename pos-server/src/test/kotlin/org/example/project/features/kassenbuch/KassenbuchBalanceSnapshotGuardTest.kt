package org.example.project.features.kassenbuch

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.features.document.domain.service.DocumentManagementService
import org.example.project.features.document.domain.service.PdfGenerationService
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.kassenbuch.data.service.KassenbuchServiceImpl
import org.example.project.features.setup.domain.models.ShopInfoRecord
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.documentRow
import org.example.project.testutils.seed.closing.fiscalRows
import org.example.project.testutils.seed.closing.headers
import org.example.project.testutils.seed.closing.kassenbuchServiceOf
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
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Round-3 KABS-3 (Anhang C p. 56): balance-snapshot entry types are guarded at the SERVICE level.
 *
 * - CLOSING_BALANCE is rejected outright (a count is the Kassensturz/DifferenzSollIst flow's job).
 * - OPENING_BALANCE is only a genuine Anfangsbestand on a virgin book: zero running balance AND no
 *   prior ZBon closing.
 *
 * (Client mirror of these guards is a separate follow-up.)
 */
@DisplayName("Kassenbuch balance-snapshot creation guards (KABS-3)")
@Tag("testdb")
class KassenbuchBalanceSnapshotGuardTest {
    private val DEV = "test-device"

    private lateinit var service: KassenbuchServiceImpl
    private lateinit var db: TestDbScope
    private lateinit var shop: ShopInfoRecord
    private lateinit var employee: EmployeeRecord
    private lateinit var emp: String

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()

        // Real TseServiceFactory: with no global TSE config it falls back to DISABLED mode, whose
        // signTransaction returns null (no signing, no FAIL/QUEUE branch) — safe with noop proxies.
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
    // Fakes (mirror KassenbuchSignedEntryServiceTest wiring)
    // -------------------------------------------------------------------------

    private inline fun <reified T : Any> noopProxy(): T {
        @Suppress("UNCHECKED_CAST")
        return Proxy.newProxyInstance(
            T::class.java.classLoader,
            arrayOf(T::class.java),
        ) { _, method, _ ->
            throw NotImplementedError("Stub: ${T::class.simpleName}.${method.name} should not be called")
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
                // createEntry reads the shop's Beleg-age limit for its date guard.
                "getKassenbuchMaxBelegAgeDays" -> org.example.project.core.utils.KassenbuchBelegDateRule.DEFAULT_MAX_AGE_DAYS
                "getTseConfig" ->
                    org.example.project.core.domain.dto.tse.TseConfigDto.TseConfig(
                        timeAdminPin = "00000",
                    )
                else -> throw NotImplementedError(
                    "Stub: IShopConfigurationManager.${method.name} should not be called",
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
        ) { _, method, _ ->
            throw NotImplementedError("PdfGenerationService.${method.name} should not be called")
        } as PdfGenerationService
    }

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

    private fun openingBalanceRequest(
        amount: String,
        docId: Long,
    ) = KassenbuchDto.CreateKassenbuchEntryRequestDto(
        entryType = KassenbuchEntryType.OPENING_BALANCE,
        lines = listOf(KassenbuchDto.EntryLineDto(vatRate = "0", amount = amount)),
        belegtext = "Anfangsbestand",
        documentId = docId,
    )

    private fun closingBalanceRequest(
        amount: String,
        docId: Long,
    ) = KassenbuchDto.CreateKassenbuchEntryRequestDto(
        entryType = KassenbuchEntryType.CLOSING_BALANCE,
        lines = listOf(KassenbuchDto.EntryLineDto(vatRate = "0", amount = amount)),
        belegtext = "Endbestand",
        documentId = docId,
    )

    /** Seed a positive-balance entry directly via the repository (bypasses the service guard). */
    private fun seedCashSale(amount: String) =
        run {
            db.seed.kassenbuchEntry(
                shopId = shop.shopId,
                employeeId = employee.id,
                headerData =
                    KassenbuchDto.KassenbuchData(
                        entryType = KassenbuchEntryType.CASH_SALE,
                        belegNr = "2026-07-9000",
                        vorzBetrag = amount,
                        belegDatum = "16.07.2026",
                        belegtext = "Barumsatz",
                    ),
                lineItemsData = listOf(KassenbuchDto.LineItemData(vorzBetrag = amount, ustSatz = "19")),
            )
        }

    // -------------------------------------------------------------------------
    // Tests
    // -------------------------------------------------------------------------

    @Test
    fun `OPENING_BALANCE is rejected when the running balance is non-zero`() =
        runBlocking {
            seedCashSale("100.0")
            val docId = newDocumentId("anfang.pdf")

            val ex =
                assertFailsWith<PosException> {
                    service.createEntry(emp, DEV, openingBalanceRequest("50.0", docId))
                }
            assertEquals(HttpStatusCode.Conflict, ex.httpStatus)
            assertTrue(ex.message!!.contains("virgin"), "message points to the virgin-book precondition")
            Unit
        }

    @Test
    fun `OPENING_BALANCE is rejected when a prior ZBon closing exists`() =
        runBlocking {
            // Balance is still zero, but a prior day was already closed.
            db.fiscalRows.zBonFullDay(shop.shopId, employee.id, nummer = 1L)
            val docId = newDocumentId("anfang.pdf")

            val ex =
                assertFailsWith<PosException> {
                    service.createEntry(emp, DEV, openingBalanceRequest("50.0", docId))
                }
            assertEquals(HttpStatusCode.Conflict, ex.httpStatus)
            assertTrue(ex.message!!.contains("priorClosingExists=true"))
            Unit
        }

    @Test
    fun `CLOSING_BALANCE is always rejected and points to the Kassensturz flow`() =
        runBlocking {
            val docId = newDocumentId("endbestand.pdf")

            val ex =
                assertFailsWith<PosException> {
                    service.createEntry(emp, DEV, closingBalanceRequest("50.0", docId))
                }
            assertEquals(HttpStatusCode.Conflict, ex.httpStatus)
            assertTrue(
                ex.message!!.contains("Kassensturz") || ex.message!!.contains("DifferenzSollIst"),
                "message routes to the count/Kassensturz flow",
            )
            Unit
        }

    @Test
    fun `OPENING_BALANCE succeeds on a virgin book (zero balance, no prior closing)`() =
        runBlocking {
            val docId = newDocumentId("anfang.pdf")

            service.createEntry(emp, DEV, openingBalanceRequest("200.0", docId))

            run {
                val header = db.headers().last()
                assertEquals(KassenbuchEntryType.OPENING_BALANCE, header.entryType)
                // A genuine opening establishes the starting cash: currentBalance = the fill amount.
                assertEquals(0, java.math.BigDecimal("200.00").compareTo(header.currentBalance))
            }
            Unit
        }
}
