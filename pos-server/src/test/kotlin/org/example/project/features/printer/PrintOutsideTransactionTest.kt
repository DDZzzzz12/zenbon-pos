package org.example.project.features.printer

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.coroutines.runBlocking
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.printer.PrinterDto
import org.example.project.core.domain.enums.bill.TipRecipient
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.setup.BeepMode
import org.example.project.core.domain.enums.setup.Language
import org.example.project.core.domain.enums.setup.PrinterType
import org.example.project.core.error.PosErrorCode
import org.example.project.core.error.ProblemDetail
import org.example.project.db.Transactor
import org.example.project.features.bill.BillServiceRig
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.bill.data.service.BillServiceImpl
import org.example.project.features.bill.domain.service.SaleSigningGateway
import org.example.project.features.printer.data.service.PrinterServiceImpl
import org.example.project.features.printer.domain.models.PrinterLocationChange
import org.example.project.features.printer.domain.models.PrinterSetupChange
import org.example.project.features.printer.domain.repository.PrintJobHistoryRepository
import org.example.project.features.printer.domain.repository.PrinterConfigurationRepository
import org.example.project.features.printer.domain.repository.PrinterLocationRepository
import org.example.project.features.printer.domain.service.PrinterService
import org.example.project.features.tse.data.service.TseSaleSigningGateway
import org.example.project.infrastructure.errors.PosException
import org.example.project.printer.core.domain.factory.PrinterServiceFactory
import org.example.project.printer.core.domain.service.PrintServiceInterface
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.orderItemInSession
import org.example.project.testutils.seed.sales.SeededRebookFixture
import org.example.project.testutils.seed.sales.zBonFullDay
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.testJson
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import org.koin.core.context.loadKoinModules
import org.koin.dsl.module
import java.util.Collections
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * No printer I/O runs inside a database transaction (slice-2 Review Focus 1): the real [PrinterServiceImpl] prints a
 * bill, a reference print, a Z-Bon and a test page through a transport double that records whether a transaction of
 * the engine's [Transactor] is open on its thread when the bytes are sent; none may be. A transport that throws still
 * leaves exactly one `FAILED` history row carrying its message, and the caller answers as before (502
 * `PRINTER_UNAVAILABLE`, or `success = false` for the test page). Only the transport is replaced; services,
 * repositories and the database are real.
 *
 * On TestDb (step 5 S4e): the H2 version asked Exposed's `TransactionManager.currentOrNull()`; the engine's own
 * `Transactor.isInTransaction()` answers the same question for the native Postgres engine.
 */
@Tag("testdb")
@DisplayName("Printer I/O runs outside every transaction")
class PrintOutsideTransactionTest {
    private val deviceId = "print-outside-tx-device"

    @AfterEach
    fun resetBillNumberTracker() = BillNumberTracker.clearAll()

    /** Stands in for the printer: records whether a transaction is open at [print] time, then succeeds or throws. */
    private class RecordingTransport(
        private val failure: String? = null,
    ) : PrintServiceInterface {
        val transactionsAtPrint: MutableList<Boolean> = Collections.synchronizedList(mutableListOf())

        override suspend fun print(
            data: ByteArray,
            printerIdentifier: String,
        ): String {
            transactionsAtPrint += GlobalContext.get().get<Transactor>().isInTransaction()
            failure?.let { throw IllegalStateException(it) }
            return "printed"
        }
    }

    /** The shop's config with printing switched on; everything else is the real manager. */
    private object PrintingEnabled : IShopConfigurationManager by ShopConfigurationManager {
        override suspend fun isPrinterSettingsEnabled(): Boolean = true
    }

    private fun printerService(transport: RecordingTransport): PrinterServiceImpl {
        val koin = GlobalContext.get()
        return PrinterServiceImpl(
            printerConfigRepository = koin.get<PrinterConfigurationRepository>(),
            printerLocationRepository = koin.get<PrinterLocationRepository>(),
            printJobHistoryRepository = koin.get<PrintJobHistoryRepository>(),
            printFormatterService = koin.get(),
            printerServiceFactory = PrinterServiceFactory(transport, transport, transport),
            shopInfoService = koin.get(),
            ippPrinterService = koin.get(),
            pdfGenerationService = koin.get(),
            tx = koin.get(),
        )
    }

    /** A default network printer at a bill-printing location; returns the location id. */
    private fun TestDbScope.configurePrinter(): Long =
        seed.write {
            seed
                .repository<PrinterLocationRepository>()
                .create(
                    PrinterLocationChange(
                        printerLocation = "POT_BAR",
                        printBill = true,
                        language = Language.GERMAN,
                        beepMode = BeepMode.DISABLED,
                        setup = PrinterSetupChange(PrinterType.NETWORK, "Bon", "127.0.0.1", 9100, true, null),
                        categoryIds = emptyList(),
                    ),
                ).id
        }

    private fun TestDbScope.historyRows(): List<Pair<PrinterDto.PrintJobStatus, String?>> =
        sql.rows("SELECT status, error_message FROM print_job_history ORDER BY id").map {
            PrinterDto.PrintJobStatus.valueOf(it["status"] as String) to it["error_message"] as String?
        }

    private fun TestDbScope.assertOneFailedRow(message: String) = assertEquals(listOf(PrinterDto.PrintJobStatus.FAILED to message), historyRows())

    private fun assertPrintedOutsideTransactions(transport: RecordingTransport) {
        assertEquals(1, transport.transactionsAtPrint.size, "the transport is called once")
        assertEquals(listOf(false), transport.transactionsAtPrint.toList(), "no transaction is open while the printer is written to")
    }

    // ---- bill ----

    private fun billServiceWith(printer: PrinterService): BillServiceImpl {
        val koin = GlobalContext.get()
        return BillServiceRig.billService(
            mapOf(
                PrinterService::class.java to printer,
                IShopConfigurationManager::class.java to PrintingEnabled,
                SaleSigningGateway::class.java to TseSaleSigningGateway(koin.get(), koin.get(), PrintingEnabled, koin.get(), koin.get()),
            ),
        )
    }

    private fun TestDbScope.printBill(transport: RecordingTransport) {
        val fixture = SeededRebookFixture(seed, deviceId)
        fixture.withSimulationTse {
            val sale = fixture.closeSale(TipRecipient.EMPLOYEE)
            configurePrinter()
            runBlocking { billServiceWith(printerService(transport)).printBill(sale.billId.toString(), sale.closerId, bewirtungsbeleg = false) }
        }
    }

    @Test
    fun `a bill print holds no transaction while printing`() =
        testDbApp { _, db ->
            val transport = RecordingTransport()
            db.printBill(transport)
            assertPrintedOutsideTransactions(transport)
            assertEquals(listOf(PrinterDto.PrintJobStatus.SUCCESS to null), db.historyRows())
        }

    @Test
    fun `a failing bill print answers 502 and writes one FAILED history row`() =
        testDbApp { _, db ->
            val transport = RecordingTransport(failure = "paper out")
            val error = assertFailsWith<PosException> { db.printBill(transport) }
            assertEquals(PosErrorCode.PRINTER_UNAVAILABLE, error.code)
            assertEquals(HttpStatusCode.BadGateway, error.httpStatus)
            assertEquals("paper out", error.message)
            assertPrintedOutsideTransactions(transport)
            db.assertOneFailedRow("paper out")
        }

    // ---- reference print and Z-Bon, through their routes ----

    private fun usePrinter(transport: RecordingTransport) = loadKoinModules(module { single<PrinterService> { printerService(transport) } })

    private suspend fun HttpClient.setPrinting(
        adminToken: String,
        enabled: Boolean,
    ) {
        val response =
            put("/api/v1/config/1/print-settings") {
                bearerAuth(adminToken)
                setBody(TextContent("""{"enabled": $enabled}""", ContentType.Application.Json))
            }
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
    }

    private suspend fun assertPrinterUnavailable(
        response: HttpResponse,
        message: String,
    ) {
        val body = response.bodyAsText()
        assertEquals(HttpStatusCode.BadGateway, response.status, body)
        assertEquals(PosErrorCode.PRINTER_UNAVAILABLE.name, testJson.decodeFromString<ProblemDetail>(body).code, body)
        assertTrue(body.contains(message), "the printer's reason reaches the caller: $body")
    }

    private fun referencePrint(
        transport: RecordingTransport,
        assertions: suspend TestDbScope.(HttpResponse) -> Unit,
    ) {
        var tableId = 0L
        var itemId = 0L
        testDbApp(
            setupData = { db ->
                db.seed.admin()
                db.seed.shop()
                val tws = db.seed.tableWithSession("POT_REF")
                tableId = tws.tableId
                itemId = db.seed.orderItemInSession(tws.sessionId, ItemStatus.OPEN)
                db.configurePrinter()
                usePrinter(transport)
            },
        ) { client, db ->
            val admin = TestAuthHelper.loginAsAdmin(client)
            client.setPrinting(admin, enabled = true)
            try {
                val response =
                    client.post("/api/orders/reference-print") {
                        bearerAuth(admin)
                        setBody(TextContent("""{"tableId": $tableId, "orderItemIds": [$itemId]}""", ContentType.Application.Json))
                    }
                db.assertions(response)
            } finally {
                client.setPrinting(admin, enabled = false)
            }
        }
    }

    @Test
    fun `a reference print holds no transaction while printing`() {
        val transport = RecordingTransport()
        referencePrint(transport) { response ->
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            assertEquals(listOf(PrinterDto.PrintJobStatus.SUCCESS to null), historyRows())
        }
        assertPrintedOutsideTransactions(transport)
    }

    @Test
    fun `a failing reference print answers 502 and writes one FAILED history row`() {
        val transport = RecordingTransport(failure = "cover open")
        referencePrint(transport) { response ->
            assertPrinterUnavailable(response, "cover open")
            assertOneFailedRow("cover open")
        }
        assertPrintedOutsideTransactions(transport)
    }

    private fun zBonPrint(
        transport: RecordingTransport,
        assertions: suspend TestDbScope.(HttpResponse) -> Unit,
    ) {
        var zBonId = 0L
        testDbApp(
            setupData = { db ->
                val admin = db.seed.admin()
                val shop = db.seed.shop()
                zBonId = db.seed.zBonFullDay(shop.shopId, admin.id)
                db.configurePrinter()
                usePrinter(transport)
            },
        ) { client, db ->
            val admin = TestAuthHelper.loginAsAdmin(client)
            db.assertions(client.post("/api/z-bon/$zBonId/print") { bearerAuth(admin) })
        }
    }

    @Test
    fun `a Z-Bon print, called the way ZBonRoutes calls it, holds no transaction while printing`() {
        val transport = RecordingTransport()
        zBonPrint(transport) { response -> assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText()) }
        assertPrintedOutsideTransactions(transport)
    }

    @Test
    fun `a failing Z-Bon print answers 502 and, as before, writes no history row`() {
        val transport = RecordingTransport(failure = "printer offline")
        zBonPrint(transport) { response ->
            assertPrinterUnavailable(response, "printer offline")
            assertEquals(emptyList(), historyRows())
        }
        assertPrintedOutsideTransactions(transport)
    }

    // ---- test page ----

    @Test
    fun `a test print holds no transaction while printing`() =
        testDbApp { _, db ->
            val transport = RecordingTransport()
            val locationId = db.configurePrinter()
            val result = runBlocking { printerService(transport).testPrint(locationId, "M001") }
            assertTrue(result.success, result.message)
            assertPrintedOutsideTransactions(transport)
            assertEquals(listOf(PrinterDto.PrintJobStatus.SUCCESS to null), db.historyRows())
        }

    @Test
    fun `a failing test print answers success=false and writes one FAILED history row`() =
        testDbApp { _, db ->
            val transport = RecordingTransport(failure = "paper jam")
            val locationId = db.configurePrinter()
            val result = runBlocking { printerService(transport).testPrint(locationId, "M001") }
            assertFalse(result.success)
            assertEquals("paper jam", result.message)
            assertPrintedOutsideTransactions(transport)
            db.assertOneFailedRow("paper jam")
        }
}
