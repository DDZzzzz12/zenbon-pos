package org.example.project.features.kassenbuch

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.features.document.domain.service.DocumentManagementService
import org.example.project.features.document.domain.service.PdfGenerationService
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.kassenbuch.data.service.KassenbuchServiceImpl
import org.example.project.features.setup.domain.models.ShopInfoRecord
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.backdateHeader
import org.example.project.testutils.seed.closing.kassenbuchServiceOf
import org.example.project.testutils.seed.kassenbuchDocuments
import org.example.project.testutils.seed.kassenbuchEntry
import org.example.project.testutils.seed.kassenbuchTseSigner
import org.example.project.testutils.seed.tseVorgangSigner
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import kotlin.test.assertEquals

/**
 * FO-43: the Kassenbuch list is in date order, newest first.
 *
 * `getEntryHistory` re-sorted the repository's `created_at DESC` result by Beleg-Nr, but Beleg-Nr
 * repeat per cash book (each book numbers from its own counter), so across books the list came out in
 * counter order — not date order — and a Tresor entry from this morning sat below a Ladenkasse entry
 * from last week. The ordering is listing only: the DATEV/DSFinV-K exports read the repository
 * directly and are unaffected.
 */
@DisplayName("Kassenbuch entry history — date order across cash books (FO-43)")
@Tag("testdb")
class KassenbuchEntryHistoryOrderTest {
    private lateinit var db: TestDbScope

    private lateinit var service: KassenbuchServiceImpl
    private lateinit var shop: ShopInfoRecord
    private lateinit var employee: EmployeeRecord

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
    }

    @AfterEach
    fun teardown() = db.close()

    @Test
    fun `entries of two books come back newest first although their Beleg-Nr interleave`() {
        val tresor = run { db.seed.cashBook(shop.shopId, "Tresor", isFiscal = false, datevAccount = "1010") }

        // Booking order (created_at), with each book's own Beleg-Nr counter: the newest entry has the
        // SMALLEST number, so a Beleg-Nr sort cannot give date order.
        seed("ladenkasse-0005", belegNr = "2026-10-0005", cashBookId = null, createdAt = at(1, 10))
        seed("tresor-0001", belegNr = "2026-10-0001", cashBookId = tresor.id, createdAt = at(1, 11))
        seed("ladenkasse-0006", belegNr = "2026-10-0006", cashBookId = null, createdAt = at(2, 8))
        seed("tresor-0002", belegNr = "2026-10-0002", cashBookId = tresor.id, createdAt = at(2, 9))

        val history = runBlocking { service.getEntryHistory("2026-10-01", "2026-10-02", unlinkedOnly = false, cashBookId = null) }

        assertEquals(
            listOf("tresor-0002", "ladenkasse-0006", "tresor-0001", "ladenkasse-0005"),
            history.map { it.belegtext },
        )
    }

    @Test
    fun `entries sharing one timestamp come back newest id first`() {
        seed("first", belegNr = "2026-10-0001", cashBookId = null, createdAt = at(1, 10))
        seed("second", belegNr = "2026-10-0002", cashBookId = null, createdAt = at(1, 10))
        seed("third", belegNr = "2026-10-0003", cashBookId = null, createdAt = at(1, 10))

        val history = runBlocking { service.getEntryHistory("2026-10-01", "2026-10-01", unlinkedOnly = false, cashBookId = null) }

        assertEquals(listOf("third", "second", "first"), history.map { it.belegtext })
    }

    // ---- fixtures ------------------------------------------------------------

    private fun at(
        day: Int,
        hour: Int,
    ) = LocalDateTime(2026, 10, day, hour, 0)

    private fun seed(
        label: String,
        belegNr: String,
        cashBookId: Long?,
        createdAt: LocalDateTime,
    ) {
        run {
            val header =
                db.seed.kassenbuchEntry(
                    shopId = shop.shopId,
                    employeeId = employee.id,
                    headerData =
                        KassenbuchDto.KassenbuchData(
                            entryType = KassenbuchEntryType.CASH_SALE,
                            belegNr = belegNr,
                            vorzBetrag = "10.00",
                            belegDatum = "01.10.2026",
                            belegtext = label,
                            cashBookId = cashBookId,
                        ),
                    lineItemsData = listOf(KassenbuchDto.LineItemData(vorzBetrag = "10.00")),
                )
            db.seed.backdateHeader(header, createdAt)
        }
    }

    private val configManager: IShopConfigurationManager by lazy {
        Proxy.newProxyInstance(
            IShopConfigurationManager::class.java.classLoader,
            arrayOf(IShopConfigurationManager::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getDefaultCurrency" -> "EUR"
                else -> throw NotImplementedError("IShopConfigurationManager.${method.name} should not be called")
            }
        } as IShopConfigurationManager
    }

    private inline fun <reified T : Any> stub(): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
            throw NotImplementedError("${T::class.simpleName}.${method.name} should not be called")
        } as T
}
