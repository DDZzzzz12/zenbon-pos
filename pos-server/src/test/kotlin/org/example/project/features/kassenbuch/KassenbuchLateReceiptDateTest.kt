package org.example.project.features.kassenbuch

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.minus
import kotlinx.datetime.number
import kotlinx.datetime.plus
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.dto.tse.TseConfigDto
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.error.PosErrorCode
import org.example.project.features.document.domain.service.DocumentManagementService
import org.example.project.features.document.domain.service.PdfGenerationService
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.kassenbuch.data.service.KassenbuchServiceImpl
import org.example.project.features.kassenbuch.domain.models.CashBookRecord
import org.example.project.features.setup.domain.models.ShopInfoRecord
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.documentRow
import org.example.project.testutils.seed.closing.fiscalRows
import org.example.project.testutils.seed.closing.fundFirstShop
import org.example.project.testutils.seed.closing.kassenbuchServiceOf
import org.example.project.testutils.seed.closing.kassensturz
import org.example.project.testutils.seed.kassenbuchDocuments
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

/**
 * A receipt keeps its own date; the booking time decides the period.
 *
 * `KassenbuchEntryGuards.requireOpenPeriod` refused any entry whose Beleg date fell on or before the
 * book's last close. For the fiscal Ladenkasse that close is the latest Z-Bon, compared by *date*,
 * so after a Z-Bon a cash expense dated the same day — or a receipt from yesterday handed in this
 * morning — could not be booked at all (E2E-2026-09-20 round 2, Q). Every other consumer already
 * assigns an entry to its period by `created_at`, the TSE-attested booking time: the Z-Bon sweep
 * takes every unswept entry, DSFinV-K selects by Z-Bon / `created_at`, the DATEV exports select by
 * `created_at` (`KassenbuchExportSource` via `KassenbuchRecordRepository.entriesCreatedBetween`),
 * and the Kassensturz locks by `created_at`. The guard was the one place a typed date decided the period.
 *
 * The rule now: a Beleg date may lie inside a closed period — the entry lands in the open period by
 * its booking time and keeps its real date — but not in the future, and not further back than the
 * shop's limit (default 31 days). The limit replaces the old protection against `01.01.1999`.
 */
@DisplayName("Kassenbuch — late receipts keep their date and book into the open period")
@Tag("testdb")
class KassenbuchLateReceiptDateTest {
    private lateinit var db: TestDbScope

    private val dev = "late-receipt-device"
    private val today = currentTimeStamp().date

    /** The shop setting the fake config answers with; tests change it before calling the service. */
    private var maxAgeDays = 31

    private lateinit var service: KassenbuchServiceImpl
    private lateinit var shop: ShopInfoRecord
    private lateinit var employee: EmployeeRecord
    private lateinit var emp: String

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
        service =
            db.seed.kassenbuchServiceOf(
                terminalRepository = db.seed.repository(),
                documents =
                    db.seed.kassenbuchDocuments(
                        pdfGenerationService = stub<PdfGenerationService>(),
                        documentManagementService = stub<DocumentManagementService>(),
                    ),
                configManager = configManager,
                signer =
                    db.seed.kassenbuchTseSigner(
                        configManager,
                        org.example.project.features.tse.domain.factory.TseServiceFactory(
                            tseSignClient = stub(),
                            signer = db.seed.tseVorgangSigner(stub(), stub(), stub()),
                        ),
                        stub(),
                    ),
            )
        shop = db.seed.shop()
        employee = db.seed.admin()
        emp = employee.id.toString()
        // F59: the 7.50 expenses below need cash in the Ladenkasse (Kassenminus guard); what these
        // tests assert is the Beleg date, not the balance.
        db.seed.fundFirstShop("100.00")
        run {
            db.fiscalRows.terminal(
                deviceId = dev,
                clientId = "client-late",
                isActive = true,
                tseClientRegistered = true,
                registeredAt = currentTimeStamp(),
                lastSeenAt = currentTimeStamp(),
            )
        }
    }

    @AfterEach
    fun teardown() = db.close()

    @Test
    fun `after today's Z-Bon a cash expense dated today can still be booked`() {
        zBonClosedAt(LocalDateTime(today, LocalTime(0, 1)))

        val response = runBlocking { service.createEntry(emp, dev, expense(today)) }

        assertEquals(germanDate(today), response.entries.first().belegDatum, "the receipt keeps its real date")
    }

    @Test
    fun `a receipt from yesterday handed in after yesterday's Z-Bon keeps its date`() {
        val yesterday = today.minus(DatePeriod(days = 1))
        zBonClosedAt(LocalDateTime(yesterday, LocalTime(23, 0)))

        val response = runBlocking { service.createEntry(emp, dev, expense(yesterday)) }

        assertEquals(germanDate(yesterday), response.entries.first().belegDatum)
    }

    @Test
    fun `a Tresor receipt dated inside a counted period is booked into the open period`() {
        val tresor = db.seed.cashBook(shop.shopId, "Tresor", isFiscal = false, datevAccount = "1010")
        val periodEnd = today.minus(DatePeriod(days = 3))
        kassensturzThrough(tresor, periodEnd)
        db.seed.fundFirstShop("100.00", tresor.id) // F59: the Tresor pays the 7.50 out of what it holds

        val response =
            runBlocking {
                service.createEntry(emp, dev, expense(periodEnd.minus(DatePeriod(days = 1)), cashBookId = tresor.id))
            }

        assertEquals(germanDate(periodEnd.minus(DatePeriod(days = 1))), response.entries.first().belegDatum)
    }

    @Test
    fun `a receipt older than the shop's limit is refused`() {
        maxAgeDays = 10

        val ex =
            assertFailsWith<PosException> {
                runBlocking { service.createEntry(emp, dev, expense(today.minus(DatePeriod(days = 11)))) }
            }

        assertEquals(PosErrorCode.VALIDATION_FAILED, ex.code)
    }

    @Test
    fun `a receipt exactly at the shop's limit is accepted`() {
        maxAgeDays = 10

        runBlocking { service.createEntry(emp, dev, expense(today.minus(DatePeriod(days = 10)))) }
    }

    @Test
    fun `the default limit refuses a receipt older than a month`() {
        val ex =
            assertFailsWith<PosException> {
                runBlocking { service.createEntry(emp, dev, expense(today.minus(DatePeriod(days = 32)))) }
            }

        assertEquals(PosErrorCode.VALIDATION_FAILED, ex.code)
    }

    @Test
    fun `a future-dated receipt is still refused`() {
        val ex =
            assertFailsWith<PosException> {
                runBlocking { service.createEntry(emp, dev, expense(today.plus(DatePeriod(days = 1)))) }
            }

        assertEquals(PosErrorCode.VALIDATION_FAILED, ex.code)
    }

    // ---- fixtures ------------------------------------------------------------

    private var docCounter = 0

    private fun expense(
        date: LocalDate,
        cashBookId: Long? = null,
    ) = KassenbuchDto.CreateKassenbuchEntryRequestDto(
        entryType = KassenbuchEntryType.CASH_EXPENSE,
        lines = listOf(KassenbuchDto.EntryLineDto(vatRate = "19", amount = "7.50")),
        belegDatum = germanDate(date),
        belegtext = "Late receipt",
        documentId = newDocumentId(),
        cashBookId = cashBookId,
    )

    private fun newDocumentId(): Long =
        db.seed.documentRow("receipt-${++docCounter}.pdf", "/nonexistent/receipt-$docCounter.pdf", "hash-late-$docCounter", employee.id)

    private fun zBonClosedAt(end: LocalDateTime) {
        db.fiscalRows.zBonOver(shop.shopId, employee.id, start = LocalDateTime(end.date, LocalTime(0, 0)), end = end, nummer = 1L)
    }

    private fun kassensturzThrough(
        book: CashBookRecord,
        periodEnd: LocalDate,
    ) = db.seed.kassensturz(
        cashBookId = book.id,
        periodEnd = periodEnd,
        closedBy = employee.id,
        bookBalance = "100.00",
        countedBalance = "100.00",
        periodStart = periodEnd.minus(DatePeriod(days = 7)),
        closedAt = LocalDateTime(periodEnd, LocalTime(23, 59)),
    )

    private fun germanDate(d: LocalDate): String = "${d.day.toString().padStart(2, '0')}.${d.month.number.toString().padStart(2, '0')}.${d.year}"

    /** TSE DISABLED, EUR, and the Beleg age limit — nothing else may be asked of the config here. */
    private val configManager: IShopConfigurationManager by lazy {
        Proxy.newProxyInstance(
            IShopConfigurationManager::class.java.classLoader,
            arrayOf(IShopConfigurationManager::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getTseMode" -> TseMode.DISABLED
                "getTseConfig" -> TseConfigDto.TseConfig(timeAdminPin = "00000")
                "getDefaultCurrency" -> "EUR"
                "getKassenbuchMaxBelegAgeDays" -> maxAgeDays
                else -> throw NotImplementedError("IShopConfigurationManager.${method.name} should not be called")
            }
        } as IShopConfigurationManager
    }

    private inline fun <reified T : Any> stub(): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
            throw NotImplementedError("${T::class.simpleName}.${method.name} should not be called")
        } as T
}
