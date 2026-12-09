package org.example.project.features.bill

import kotlinx.coroutines.runBlocking
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.tse.TseSigningNoteDto
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.domain.enums.tse.TseEntityType
import org.example.project.core.domain.enums.tse.TseFailureBehavior
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.bill.domain.service.SaleSigningAttempt
import org.example.project.features.bill.domain.service.SaleSigningGateway
import org.example.project.features.bill.domain.service.SaleSigningRequest
import org.example.project.features.order.OrderServiceRig
import org.example.project.features.order.RecordingSaleSigning
import org.example.project.features.printer.domain.service.PrinterService
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.fiscalTerminal
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy

/**
 * [BillSettleRaces] on real PostgreSQL (the Storno race of [StornoConcurrencyTest] included), with true parallel
 * connections and REPEATABLE_READ that means what it says. The services are the real ones; only the TSE signing
 * (nothing signed) and the printer (never reached, printing is off) are stood in for.
 *
 * On TestDb (step 5 S4e): was `postgresTest` over an Exposed-created schema, the services hand-built over bridge
 * repositories; now the fresh-install baseline, the app's wiring on the native engine (`BillServiceRig`,
 * `OrderServiceRig` with the two stand-ins) and one database per test instead of one per class.
 */
@Tag("testdb")
@DisplayName("Bill settlement under concurrency on PostgreSQL")
class BillSettlePostgresConcurrencyTest {
    private val deviceId = "bill-settle-pg-device"

    /** Signs nothing: every sale is DISABLED, never queued. */
    private val unsigned =
        object : SaleSigningGateway {
            override suspend fun attempt(request: SaleSigningRequest): SaleSigningAttempt = RecordingSaleSigning.UNSIGNED

            override suspend fun attempt(
                request: SaleSigningRequest,
                mode: TseMode,
                failureBehavior: TseFailureBehavior,
            ): SaleSigningAttempt = RecordingSaleSigning.UNSIGNED

            override suspend fun enqueue(
                request: SaleSigningRequest,
                attempt: SaleSigningAttempt,
            ) = error("nothing is queued")

            override fun signingNoteFor(
                entityType: TseEntityType,
                referenceId: String,
            ): TseSigningNoteDto? = null
        }

    /** Printing is off, so no call reaches the printer. */
    private val noPrinter =
        Proxy.newProxyInstance(PrinterService::class.java.classLoader, arrayOf(PrinterService::class.java)) { _, method, _ ->
            error("printer called: ${method.name}")
        } as PrinterService

    private fun races(db: TestDbScope): BillSettleRaces {
        // The TSE mode stays the shop's default: the sale signing is stood in for, and the till is fiscal-registered.
        db.seed.shop()
        val manager = db.seed.manager(employeeNumber = "BSP_MGR", username = "bsp_mgr")
        db.seed.defaultVatRates()
        db.seed.fiscalTerminal(deviceId, "TERM-BSP")
        val cash = db.seed.paymentType("BSP_Cash")
        val category = db.seed.category("BSP_Cat")
        val product = db.seed.product(category.id, "BSP_Prod", "BSP_P", "10.0000")
        runBlocking { ShopConfigurationManager.refreshConfiguration() }
        return BillSettleRaces(
            db = db,
            bills = BillServiceRig.billService(mapOf(SaleSigningGateway::class.java to unsigned, PrinterService::class.java to noPrinter)),
            orders = OrderServiceRig.orderService(signing = unsigned, printer = noPrinter, config = ShopConfigurationManager),
            billerId = manager.id.toString(),
            deviceId = deviceId,
            cashTypeId = cash.id,
            productId = product.id,
        )
    }

    @AfterEach
    fun reset() = BillNumberTracker.clearAll()

    @Test
    fun `two bills on the same items`() = testDbApp(setupData = { races(it).twoBillsOnTheSameItems() }) { _, _ -> }

    @Test
    fun `a bill racing an order on the table`() = testDbApp(setupData = { races(it).aBillRacingAnOrderOnTheTable() }) { _, _ -> }

    @Test
    fun `two first bills of a month`() = testDbApp(setupData = { races(it).twoFirstBillsOfAMonth() }) { _, _ -> }

    @Test
    fun `two Stornos of one bill`() = testDbApp(setupData = { races(it).twoStornosOfOneBill() }) { _, _ -> }

    @Test
    fun `two plain Stornos of one bill`() = testDbApp(setupData = { races(it).twoStornosOfOneBill(restoreSession = false) }) { _, _ -> }
}
