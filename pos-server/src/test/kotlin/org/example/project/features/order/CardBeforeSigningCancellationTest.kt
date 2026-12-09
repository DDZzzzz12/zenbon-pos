package org.example.project.features.order

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ChannelResult
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.datetime.LocalDateTime
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.order.OrderDto
import org.example.project.core.domain.dto.order.OrderItemDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.domain.dto.tse.TseConfigDto
import org.example.project.core.domain.dto.tse.TseDto
import org.example.project.core.domain.dto.websocket.NotificationDto
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.domain.enums.tse.TseFailureBehavior
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.core.websocket.NotificationHub
import org.example.project.core.websocket.OutgoingFrame
import org.example.project.db.Transactor
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.bill.domain.repository.BillRepository
import org.example.project.features.bill.domain.service.BillService
import org.example.project.features.order.domain.service.OrderItemService
import org.example.project.features.order.domain.service.OrderService
import org.example.project.features.tse.data.service.TseVorgangSigner
import org.example.project.features.tse.domain.factory.TseServiceFactory
import org.example.project.features.tse.domain.provider.TseSignProvider
import org.example.project.infrastructure.di.httpClientModule
import org.example.project.infrastructure.di.reposModuleOn
import org.example.project.infrastructure.di.serializationModule
import org.example.project.infrastructure.di.servicesModule
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.fiscalTerminal
import org.example.project.testutils.seed.long
import org.example.project.testutils.seed.longOrNull
import org.example.project.testutils.seed.sales.orderLine
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.Koin
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import java.lang.reflect.Proxy
import java.util.Collections
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Pins what happens today when a till request is cancelled while its table card (the
 * `TableStatusUpdateDto` SSE frame) is being sent, which is before the Vorgang is signed.
 *
 * `NotificationService` catches every `Exception` around a send, `CancellationException` included,
 * so a cancellation that lands in the send is swallowed and the request carries on to its signing:
 * - an order and a cancel batch sign under `NonCancellable` (`signToCompletion`), so the signature
 *   completes and is linked, and the cancellation reaches the caller afterwards;
 * - a bill's attempt (`BillSigner.signOrQueue`) is cancellable, so the bill stays PENDING with no TSE
 *   transaction, which is exactly what the pending sweeper re-drives.
 *
 * Rethrowing the `CancellationException` in `NotificationService` without first moving the order and
 * cancel cards after `signToCompletion` would strand both PENDING, and nothing sweeps orders or
 * cancellation batches. These tests fail if that happens.
 *
 * The cancellation is injected through the hub's own seam: an SSE connection whose channel cancels the
 * request job and throws `CancellationException` when the first table card is offered to it, as a
 * suspending send observing the cancellation would. The throw is synthetic: today's `broadcastToAll` has no
 * suspension point, so in production a cancellation cannot surface inside that `try` yet. It models a future
 * suspending send, and the `cancel()` models a client disconnecting at that moment. The services come from the
 * production Koin modules in an isolated application (the rig of `SaleSigningCharacterisationTest`); only the
 * TSE device is replaced, by one that quick-signs.
 */
@Tag("testdb")
@DisplayName("A request cancelled while its table card is sent (NotificationService swallows the cancellation)")
class CardBeforeSigningCancellationTest {
    private enum class Site { CREATE_ORDER, CANCEL_ITEMS, CREATE_BILL }

    private class Fixture(
        val employeeId: String,
        val sessionId: Long,
        val tableId: Long,
        val productId: Long,
        val itemIds: List<Long>,
        val paymentTypeId: Long,
    )

    /** What one cancelled call left behind. */
    private class Outcome(
        val fixture: Fixture,
        val failure: Throwable?,
        val cardsCancelled: Int,
        val deviceCalls: List<String>,
        val koin: Koin,
    )

    @AfterEach
    fun reset() = BillNumberTracker.clearAll()

    @Test
    fun `an order cancelled while its card is sent is still signed`() =
        scenario(Site.CREATE_ORDER) { run, db ->
            assertCancelledDuringCard(run)
            assertEquals(1, run.deviceCalls.count { it == "quickSign" }, "the order is signed once: ${run.deviceCalls}")
            val order = db.sql.rows("SELECT tse_signing_status, tse_transaction_id FROM t_order WHERE table_session_id = ?", run.fixture.sessionId).single()
            assertEquals(TseSigningStatus.SIGNED.name, order["tse_signing_status"])
            assertTrue(order["tse_transaction_id"] != null, "the signed TSE transaction is linked")
            assertTrue(db.queueRows().isEmpty(), "nothing is queued")
        }

    @Test
    fun `a cancel batch cancelled while its card is sent is still signed`() =
        scenario(Site.CANCEL_ITEMS) { run, db ->
            assertCancelledDuringCard(run)
            assertEquals(1, run.deviceCalls.count { it == "quickSign" }, "the batch is signed once: ${run.deviceCalls}")
            val rows =
                run.fixture.itemIds.map { id ->
                    db.sql.rows("SELECT tse_signing_status, tse_transaction_id FROM cancellation WHERE order_item_id = ?", id).single()
                }
            assertEquals(List(rows.size) { TseSigningStatus.SIGNED.name }, rows.map { it["tse_signing_status"] })
            assertTrue(rows.all { it["tse_transaction_id"] != null }, "the signed TSE transaction is linked to every row")
            assertEquals(
                List(rows.size) { ItemStatus.CANCELLED.name },
                run.fixture.itemIds.map { db.sql.string("SELECT item_status FROM t_order_item WHERE id = ?", it) },
            )
            assertTrue(db.queueRows().isEmpty(), "nothing is queued")
        }

    @Test
    fun `a sale cancelled while its card is sent stays PENDING for the sweeper`() =
        scenario(Site.CREATE_BILL) { run, db ->
            assertCancelledDuringCard(run)
            assertEquals(0, run.deviceCalls.count { it == "quickSign" }, "the cancellable attempt never reaches the device: ${run.deviceCalls}")
            val bill = db.sql.rows("SELECT id, tse_signing_status, tse_transaction_id FROM bill WHERE table_session = ?", run.fixture.sessionId).single()
            assertEquals(TseSigningStatus.PENDING.name, bill["tse_signing_status"])
            assertEquals(null, bill.longOrNull("tse_transaction_id"), "no TSE transaction is linked")
            assertTrue(db.queueRows().isEmpty(), "nothing is queued")
            val stranded = runBlocking { run.koin.get<Transactor>().run { run.koin.get<BillRepository>().strandedPendingSales(FAR_FUTURE) } }
            assertEquals(listOf(bill.long("id")), stranded, "the pending sweeper picks the bill up")
        }

    private fun assertCancelledDuringCard(run: Outcome) {
        assertEquals(1, run.cardsCancelled, "the cancellation landed in the table card")
        assertTrue(run.failure is CancellationException, "the cancellation reaches the caller; got ${run.failure}")
    }

    // ── scenario driver ──────────────────────────────────────────────────────────────────────────

    private fun scenario(
        site: Site,
        check: (Outcome, TestDbScope) -> Unit,
    ) = testDbApp(setupData = { it.seed.shop() }) { _, db ->
        val deviceCalls: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val koin = isolatedKoin(db, deviceCalls)
        val card = CancellingCardChannel()
        try {
            val fixture = db.seed.seed(site)
            ShopConfigurationManager.setTseConfig(
                TseConfigDto.TseConfig(mode = TseMode.NORMAL, timeAdminPin = "86420", failureBehavior = TseFailureBehavior.QUEUE),
            )
            NotificationHub.addSseConnection(CONNECTION_ID, "card-watcher", card)
            deviceCalls.clear()
            val failure =
                supervisorScope {
                    val call = async(start = CoroutineStart.LAZY) { invoke(site, koin, fixture) }
                    card.caller = call
                    call.start()
                    runCatching { call.await() }.exceptionOrNull()
                }
            check(Outcome(fixture, failure, card.cancelled, synchronized(deviceCalls) { deviceCalls.toList() }, koin), db)
        } finally {
            NotificationHub.removeConnection(CONNECTION_ID)
            ShopConfigurationManager.setTseConfig(
                TseConfigDto.TseConfig(mode = TseMode.DISABLED, timeAdminPin = "86420", failureBehavior = TseFailureBehavior.QUEUE),
            )
            koin.close()
        }
    }

    /**
     * An SSE connection's channel that, on the first table card offered to it, cancels [caller] and throws
     * [CancellationException] out of the send, as a suspending send observing that cancellation would.
     */
    private class CancellingCardChannel(
        private val delegate: Channel<OutgoingFrame> = Channel(Channel.UNLIMITED),
    ) : SendChannel<OutgoingFrame> by delegate {
        @Volatile var caller: Job? = null

        @Volatile var cancelled = 0

        override fun trySend(element: OutgoingFrame): ChannelResult<Unit> {
            val isCard = element is OutgoingFrame.Event && element.event.message is NotificationDto.TableStatusUpdateDto
            if (isCard && cancelled == 0) {
                cancelled++
                checkNotNull(caller) { "the card was sent before the request started" }.cancel()
                throw CancellationException("request cancelled while its table card was sent")
            }
            return delegate.trySend(element)
        }
    }

    private suspend fun invoke(
        site: Site,
        koin: Koin,
        fixture: Fixture,
    ) {
        when (site) {
            Site.CREATE_ORDER ->
                koin.get<OrderService>().createOrder(
                    request =
                        OrderDto.CreateOrderRequestDto(
                            tableInfoId = fixture.sessionId,
                            tableId = fixture.tableId,
                            orderItems =
                                listOf(
                                    OrderItemDto.CreateOrderItemRequestDto(productId = fixture.productId, unitPrice = "6.0", quantity = 1, discount = 1.0),
                                ),
                        ),
                    employeeId = fixture.employeeId,
                    deviceId = DEVICE_ID,
                    actorCapabilities = emptySet(),
                )
            Site.CANCEL_ITEMS ->
                koin.get<OrderItemService>().cancelOrderItems(
                    item = fixture.itemIds,
                    employeeId = fixture.employeeId,
                    deviceId = DEVICE_ID,
                    reason = "card cancellation",
                    sourceTableId = fixture.tableId,
                )
            Site.CREATE_BILL ->
                koin.get<BillService>().createBill(
                    employeeId = fixture.employeeId,
                    deviceId = DEVICE_ID,
                    request =
                        BillDto.CreateBillRequestDto(
                            tableSessionId = fixture.sessionId,
                            orderItems = fixture.itemIds,
                            billAmount = "12.00",
                            tips = "0.00",
                            payments = listOf(PaymentDto.PaymentRequest("12.00", fixture.paymentTypeId)),
                        ),
                )
        }
    }

    private fun TestSeed.seed(site: Site): Fixture {
        val admin = admin(employeeNumber = "CBS_A", username = "cbs_a")
        val cash = paymentType("Bar_CBS", isCash = true)
        val vat19 = defaultVatRates().first()
        val tws = tableWithSession("CBS_1", owner = admin.id)
        val category = category("CBS Cat")
        val product = product(category.id, "CBS Product", "CBS_1", "6.0000")
        fiscalTerminal(DEVICE_ID, CLIENT_ID)
        val itemIds =
            if (site == Site.CREATE_ORDER) {
                emptyList()
            } else {
                (1..2).map { n -> orderLine(tws.sessionId, product.id, vat19, "6.00", sideNotes = "line $n") }
            }
        return Fixture(admin.id.toString(), tws.sessionId, tws.tableId, product.id, itemIds, cash.id)
    }

    private fun TestDbScope.queueRows(): List<String?> = sql.strings("SELECT reference_id FROM tse_signing_queue ORDER BY id")

    private fun isolatedKoin(
        db: TestDbScope,
        deviceCalls: MutableList<String>,
    ): Koin =
        koinApplication(createEagerInstances = false) {
            allowOverride(true)
            modules(
                serializationModule,
                httpClientModule,
                reposModuleOn { db.engine },
                servicesModule,
                module {
                    // Fresh signer and factory over the replaced device; see SaleSigningCharacterisationTest.
                    single<TseSignProvider> { device(deviceCalls) }
                    single { TseVorgangSigner(get(), get(), get(), get(), get()) }
                    single<TseServiceFactory> { TseServiceFactory(get(), get()) }
                },
            )
        }.koin

    private fun device(deviceCalls: MutableList<String>): TseSignProvider =
        Proxy.newProxyInstance(
            TseSignProvider::class.java.classLoader,
            arrayOf(TseSignProvider::class.java),
        ) { _, method, args ->
            when (method.name) {
                "toString" -> return@newProxyInstance "CardCancellationDevice"
                "hashCode" -> return@newProxyInstance 0
                "equals" -> return@newProxyInstance false
            }
            deviceCalls += method.name
            when (method.name) {
                "quickSign" ->
                    TseDto.SignResultDto(
                        success = true,
                        processType = args!![0] as String,
                        transactionNumber = 61L,
                        signature = "U0lH",
                        timestamp = 1_790_000_000L,
                        serialNumber = "AA".repeat(32),
                        signatureCounter = 92L,
                        signatureAlgorithm = "ecdsa-plain-SHA384",
                        startTimestamp = 1_790_000_000L,
                    )
                "checkHealth" ->
                    TseDto.HealthCheckResultDto(
                        healthy = true,
                        initialized = true,
                        validTime = true,
                        passedSelfTest = true,
                        remainingSignatures = 1_000L,
                        availableCapacity = 1_000L,
                    )
                "isConnected" -> true
                "getCachedMode" -> "SIMULATION"
                else -> throw UnsupportedOperationException("TseSignProvider.${method.name} is not used here")
            }
        } as TseSignProvider

    private companion object {
        const val DEVICE_ID = "cbs-device"
        const val CLIENT_ID = "CBS-CLIENT"
        const val CONNECTION_ID = "cbs-card-connection"
        val FAR_FUTURE = LocalDateTime(2999, 1, 1, 0, 0)
    }
}
