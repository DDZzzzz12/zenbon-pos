package org.example.project.features.kassenbuch

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.atTime
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.db.Isolation
import org.example.project.db.Transactor
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.kassenbuch.data.repository.KassenbuchRecordRepositoryImpl
import org.example.project.features.kassenbuch.data.service.KassenbuchServiceImpl
import org.example.project.features.setup.domain.models.ShopInfoRecord
import org.example.project.features.tse.domain.factory.TseServiceFactory
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.documentRow
import org.example.project.testutils.seed.closing.fiscalRows
import org.example.project.testutils.seed.closing.kassenbuchServiceOf
import org.example.project.testutils.seed.currentBalance
import org.example.project.testutils.seed.kassenbuchDocuments
import org.example.project.testutils.seed.kassenbuchEntry
import org.example.project.testutils.seed.kassenbuchTseSigner
import org.example.project.testutils.seed.terminal
import org.example.project.testutils.seed.tseVorgangSigner
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import kotlin.reflect.full.callSuspend
import kotlin.reflect.full.declaredFunctions
import kotlin.reflect.jvm.isAccessible
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The read methods of [KassenbuchServiceImpl] run in exactly one [Transactor.run] each, on records: no `dbQuery` of
 * their own, no entity repository (the service no longer takes one).
 *
 * The signed-entry response is the other side of the move: `createSignedEntry` maps its response through the view
 * loader inside its transaction, right after the entity writes, so the read must see the row just written.
 */
@Tag("testdb")
class KassenbuchReadTransactionTest {
    private lateinit var db: TestDbScope

    private lateinit var shop: ShopInfoRecord
    private lateinit var employee: EmployeeRecord
    private lateinit var tx: RecordingTransactor
    private lateinit var reads: KassenbuchServiceImpl

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
        shop = db.seed.shop()
        employee = db.seed.admin()
        tx = RecordingTransactor(db.engine.transactor)
        reads =
            service(tx = tx)
    }

    @AfterEach
    fun teardown() = db.close()

    @Test
    fun `history, recent, search, detail, balance and the signed TSE id open no Exposed transaction of their own`() {
        val headerId = seedEntry("Einlage Wechselgeld")
        val today = currentTimeStamp().date.toString()

        // name, the write flag the service declares, the call. A read that may create the fiscal book is a write.
        val calls: List<Triple<String, Boolean, suspend () -> Any?>> =
            listOf(
                Triple("getEntryHistory", false) { reads.getEntryHistory(today, today) },
                Triple("getRecentEntries", false) { reads.getRecentEntries(5) },
                Triple("searchEntries", false) { reads.searchEntries("WECHSELGELD") },
                Triple("getEntryById", false) { reads.getEntryById(headerId) },
                Triple("getGroupedEntryDetail", false) { reads.getGroupedEntryDetail(headerId) },
                Triple("getCurrentBalance", true) { reads.getCurrentBalance(null) },
                Triple("getAvailableCash", true) { reads.getAvailableCash(null) },
                Triple("getAvailableCash(book)", false) { reads.getAvailableCash(fiscalBookId()) },
                Triple("getCashCountExpectation", true) { reads.getCashCountExpectation() },
                Triple("getFiscalBookBalanceAt", true) { reads.getFiscalBookBalanceAt(currentTimeStamp()) },
                Triple("findFiscalBookEntriesInWindow", true) {
                    reads.findFiscalBookEntriesInWindow(currentTimeStamp().date.atTime(0, 0), currentTimeStamp().date.atTime(23, 59, 59))
                },
                Triple("signedTseTransactionId", false) { signedTseTransactionId(headerId) },
            )
        calls.forEach { (name, write, call) ->
            tx.calls.clear()
            val result = runBlocking { call() }
            assertEquals(1, tx.calls.size, "$name runs one transaction")
            assertEquals(write, tx.calls.single().write, "$name runs in a write=$write transaction")
            assertNull(tx.calls.single().outer, "$name opens no transaction around tx.run")
            assertNull(db.engine.driver.currentTransaction(), "$name leaves no transaction open")
            if (result is List<*>) assertEquals(1, result.size, "$name reads the entry")
        }
        assertNull(runBlocking { signedTseTransactionId(headerId) }, "an unsigned header has no TSE transaction id")
        assertEquals("Einlage Wechselgeld", runBlocking { reads.searchEntries("wechselgeld") }.single().belegtext, "mixed case matches")
        assertEquals(listOf(headerId), runBlocking { reads.getRecentEntries(5) }.map { it.headerId })
    }

    @Test
    fun `the signed-entry response still shows the entry just written`() {
        val writes = service()
        registerTerminal()
        val response =
            runBlocking {
                writes.createEntry(
                    employee = employee.id.toString(),
                    deviceId = DEVICE,
                    request =
                        KassenbuchDto.CreateKassenbuchEntryRequestDto(
                            entryType = KassenbuchEntryType.CASH_DEPOSIT,
                            lines = listOf(KassenbuchDto.EntryLineDto(vatRate = "0", amount = "50.00", belegtext = "Scheine")),
                            belegtext = "Einlage",
                            documentId = newDocument(),
                        ),
                )
            }
        val entry = response.entries.single()
        val detail = runBlocking { reads.getGroupedEntryDetail(entry.id) }

        assertEquals(detail.belegNr, response.belegNr, "belegNr")
        assertEquals(detail.belegNr, entry.belegNr, "the entry's belegNr")
        assertEquals(detail.headerId, entry.id, "the entry id")
        val line = detail.lineItems.single()
        assertEquals(line.vorzBetrag, entry.vorzBetrag, "the line amount")
        assertEquals(line.ustSatz, entry.uStSatz, "the line rate")
        assertEquals(detail.currentBalance.toBigDecimal().compareTo(entry.currentBalance.toBigDecimal()), 0, "the running balance")
        assertEquals(detail.createdAt, entry.createdAt, "created at")
        assertEquals(detail.employeeNumber, entry.employeeNumber, "employee")
        // TSE disabled: signing leaves no TSE row, so neither side shows one, and the stored status is the one the
        // response was built under (phase 1 stamps it before the response is mapped).
        assertNull(entry.tseTransactionId, "no TSE row in the response")
        assertNull(detail.tseTransactionId, "no TSE row in the detail")
        val stored = run { KassenbuchRecordRepositoryImpl(db.engine).findHeader(entry.id) }
        assertNotNull(stored, "the entry is stored")
        assertNotNull(stored.linkedDocumentId, "the document is linked after the response")
    }

    @Test
    fun `getCurrentBalance of a shop without a fiscal book creates it once`() {
        assertEquals(0L, fiscalBooks(), "no fiscal book before the first read")

        val first = runBlocking { reads.getCurrentBalance(null) }
        val second = runBlocking { reads.getCurrentBalance(null) }

        assertEquals(first, second, "the same balance twice")
        assertEquals(0, first.toBigDecimal().signum(), "an empty book reads zero: $first")
        assertEquals(1L, fiscalBooks(), "one fiscal book after two reads")
        assertTrue(tx.calls.all { it.write }, "a read that may create the book runs in a write transaction: ${tx.calls}")
    }

    /** The service's private `signedTseTransactionId`, which the tip payout paths call after signing. */
    private suspend fun signedTseTransactionId(headerId: Long): String? =
        KassenbuchServiceImpl::class
            .declaredFunctions
            .single { it.name == "signedTseTransactionId" }
            .apply { isAccessible = true }
            .callSuspend(reads, headerId) as String?

    private fun fiscalBooks(): Long = db.sql.long("SELECT count(*) FROM cash_book WHERE shop_id = ? AND is_fiscal = TRUE", shop.shopId)

    private fun fiscalBookId(): Long = db.sql.long("SELECT id FROM cash_book WHERE shop_id = ? AND is_fiscal = TRUE", shop.shopId)

    private fun seedEntry(text: String): Long =
        run {
            db.seed.kassenbuchEntry(
                shopId = shop.shopId,
                employeeId = employee.id,
                headerData =
                    KassenbuchDto.KassenbuchData(
                        entryType = KassenbuchEntryType.CASH_DEPOSIT,
                        belegNr = "2026-11-0001",
                        vorzBetrag = "20.00",
                        belegDatum = "15.11.2026",
                        belegtext = text,
                    ),
                lineItemsData = listOf(KassenbuchDto.LineItemData(vorzBetrag = "20.00", ustSatz = "0")),
            )
        }

    private fun newDocument(): Long = db.seed.documentRow("einlage.pdf", "/tmp/test/einlage.pdf", "hash-einlage", employee.id)

    private fun registerTerminal() =
        run {
            db.fiscalRows.terminal(
                deviceId = DEVICE,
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

    private fun service(tx: Transactor = db.engine.transactor) =
        db.seed.kassenbuchServiceOf(
            terminalRepository = db.seed.repository(),
            documents = db.seed.kassenbuchDocuments(),
            configManager = disabledTseConfig,
            tx = tx,
            signer =
                db.seed.kassenbuchTseSigner(
                    disabledTseConfig,
                    TseServiceFactory(
                        tseSignClient = failing(),
                        signer = db.seed.tseVorgangSigner(failing(), failing(), failing()),
                    ),
                    failing(),
                ),
        )

    /** One [Transactor.run] call: its write flag and the Exposed transaction already open when it was made. */
    data class RunCall(
        val write: Boolean,
        val outer: Any?,
    )

    /** Records every [run] call, then delegates to [inner]. */
    class RecordingTransactor(
        private val inner: Transactor,
    ) : Transactor {
        val calls = mutableListOf<RunCall>()

        override suspend fun <T> run(
            write: Boolean,
            isolation: Isolation,
            block: () -> T,
        ): T {
            calls += RunCall(write, if (inner.isInTransaction()) "an open transaction" else null)
            return inner.run(write, isolation, block)
        }

        override suspend fun <T> runIndependent(block: () -> T): T = inner.runIndependent(block)

        override fun isInTransaction(): Boolean = inner.isInTransaction()
    }

    /** TSE disabled, with the Beleg-age limit and currency the create and read paths ask for. */
    private val disabledTseConfig: IShopConfigurationManager by lazy {
        Proxy.newProxyInstance(
            IShopConfigurationManager::class.java.classLoader,
            arrayOf(IShopConfigurationManager::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getTseMode" -> org.example.project.core.domain.enums.setup.TseMode.DISABLED
                "getKassenbuchMaxBelegAgeDays" -> org.example.project.core.utils.KassenbuchBelegDateRule.DEFAULT_MAX_AGE_DAYS
                "getTseConfig" ->
                    org.example.project.core.domain.dto.tse.TseConfigDto
                        .TseConfig(timeAdminPin = "00000")
                "getDefaultCurrency" -> "EUR"
                else -> throw NotImplementedError("IShopConfigurationManager.${method.name} is not used by this test")
            }
        } as IShopConfigurationManager
    }

    private inline fun <reified T : Any> failing(): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
            when (method.name) {
                "toString" -> "Failing${T::class.simpleName}"
                "hashCode" -> 0
                "equals" -> false
                else -> throw NotImplementedError("${T::class.simpleName}.${method.name} must not be called by a read")
            }
        } as T

    private companion object {
        const val DEVICE = "test-device"
    }
}
