package org.example.project.features.voucher

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.yield
import org.example.project.core.auth.PriceAuthority
import org.example.project.core.domain.dto.voucher.VoucherDto
import org.example.project.core.domain.dto.websocket.NotificationDto
import org.example.project.core.domain.enums.order.OrderStatus
import org.example.project.core.domain.enums.setup.BeepMode
import org.example.project.core.domain.enums.setup.Language
import org.example.project.core.domain.enums.setup.PrinterType
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.core.domain.enums.voucher.VoucherInvalidationSource
import org.example.project.core.domain.enums.voucher.VoucherStatus
import org.example.project.core.error.PosErrorCode
import org.example.project.core.websocket.NotificationHub
import org.example.project.core.websocket.OutgoingFrame
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.bill.domain.service.SaleSigningAttempt
import org.example.project.features.order.OrderServiceRig
import org.example.project.features.order.PrintingEnabledConfig
import org.example.project.features.order.RecordingOrderPrinter
import org.example.project.features.order.RecordingSaleSigning
import org.example.project.features.printer.domain.models.PrinterLocationChange
import org.example.project.features.printer.domain.models.PrinterSetupChange
import org.example.project.features.printer.domain.repository.PrinterLocationRepository
import org.example.project.features.voucher.data.service.VoucherNumberTracker
import org.example.project.features.voucher.domain.models.NewVoucher
import org.example.project.features.voucher.domain.models.VoucherRecord
import org.example.project.features.voucher.domain.repository.VoucherRepository
import org.example.project.features.voucher.domain.service.VoucherLedger
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.decimal
import org.example.project.testutils.seed.long
import org.example.project.testutils.seed.longOrNull
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.sql.SQLException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A voucher sold into an open table session: one order line (through `OrderService.createInTransaction`) and the
 * voucher row on it, committed together. A failing voucher insert must take the order line with it, so the
 * table never carries a voucher line that sells nothing, and it must leave no trace outside the database either:
 * no TSE signature, no table notification, no kitchen ticket. Those all happen after the commit. When FAIL mode
 * cancels the committed order, its voucher is invalidated, so the cancelled sale leaves nothing redeemable — also
 * when the caller is cancelled while the AVBestellung's TSE call is in flight.
 */
@Tag("testdb")
@DisplayName("Table-session voucher sale")
class TableSessionVoucherSaleTest {
    @AfterEach
    fun resetTrackers() {
        BillNumberTracker.clearAll()
        VoucherNumberTracker.clearAll()
        NotificationHub.resetForTest()
    }

    /** The order path checks the custom price against the seller's capabilities, as the route passes them. */
    private val seller = setOf(PriceAuthority.CUSTOM_PRICE_AUTHORITY)

    private fun TestDbScope.count(table: String): Long = sql.long("SELECT count(*) FROM $table")

    /** The one voucher row: status, invalidation source, order line, number and balance. */
    private fun TestDbScope.voucher(): Map<String, Any?> =
        sql.rows("SELECT status, invalidation_source, order_item_id, voucher_number, remaining_value FROM voucher").single()

    private fun TestDbScope.orderStatus(): String? = sql.string("SELECT order_status FROM t_order")

    private fun TestDbScope.lineId(): Long = sql.long("SELECT id FROM t_order_item")

    private fun sale(sessionId: Long) = VoucherDto.CreateVoucherRequestDto(sessionId = sessionId, originalValue = "30.00")

    @Test
    fun `a sale into an open session adds one line and the voucher on it`() =
        testDbApp(
            setupData = { db ->
                val fixture = VoucherSaleFixture.seed(db.seed)
                val sessionId =
                    db.seed.tableWithSession("TV1").sessionId

                val sold =
                    runBlocking {
                        VoucherSaleFixture.voucherService().createVoucher(fixture.employeeId, VoucherSaleFixture.DEVICE_ID, sale(sessionId), seller)
                    }

                assertEquals(sessionId, sold.sessionId, "the response names the session the voucher was sold into")
                assertEquals("VS_ADM", sold.employeeNumber, "the seller's number")
                val line = db.sql.rows("SELECT id, side_notes, table_session_id FROM t_order_item").single()
                assertEquals("VOUCHER: ${sold.voucherNumber}", line["side_notes"])
                assertEquals(sessionId, line.long("table_session_id"))
                val voucher = db.voucher()
                assertEquals(sold.voucherNumber, voucher["voucher_number"])
                assertEquals(line.long("id"), voucher.longOrNull("order_item_id"))
                assertEquals(line.long("id"), sold.orderItemId)
                assertEquals(0, java.math.BigDecimal("30.00").compareTo(voucher.decimal("remaining_value")))
            },
        ) { _, _ -> }

    @Test
    fun `a failing voucher insert leaves no order line`() =
        testDbApp(
            setupData = { db ->
                val fixture = VoucherSaleFixture.seed(db.seed)
                val sessionId =
                    db.seed.tableWithSession("TV2").sessionId
                val real = GlobalContext.get().get<VoucherRepository>()
                val refusing =
                    object : VoucherRepository by real {
                        override fun create(voucher: NewVoucher): VoucherRecord = throw IllegalStateException("voucher insert refused")
                    }

                val failure =
                    runBlocking {
                        runCatching {
                            VoucherSaleFixture
                                .voucherService(vouchers = refusing)
                                .createVoucher(fixture.employeeId, VoucherSaleFixture.DEVICE_ID, sale(sessionId), seller)
                        }.exceptionOrNull()
                    }

                assertTrue(failure is IllegalStateException && failure.message == "voucher insert refused", "the insert's failure is rethrown; got $failure")
                assertEquals(0L, db.count("t_order_item"), "the order line must roll back with the voucher insert")
                assertEquals(0L, db.count("t_order"), "and so must its order")
                assertEquals(0L, db.count("voucher"))
            },
        ) { _, _ -> }

    /** Lets the kitchen print the voucher article's category, so a ticket would show up in [RecordingOrderPrinter]. */
    private fun TestDbScope.printVoucherCategory() {
        val category = sql.long("SELECT category_id FROM product WHERE product_number = 'VOU'")
        seed.write {
            seed.repository<PrinterLocationRepository>().create(
                PrinterLocationChange(
                    printerLocation = "TV_KITCHEN",
                    printBill = false,
                    language = Language.GERMAN,
                    beepMode = BeepMode.DISABLED,
                    setup = PrinterSetupChange(PrinterType.NETWORK, "TV", "127.0.0.1", 9100, false, null),
                    categoryIds = listOf(category),
                ),
            )
        }
    }

    private fun Channel<OutgoingFrame>.tableUpdates(): List<NotificationDto.TableStatusUpdateDto> {
        val updates = mutableListOf<NotificationDto.TableStatusUpdateDto>()
        while (true) {
            val frame = tryReceive().getOrNull() ?: break
            ((frame as? OutgoingFrame.Event)?.event?.message as? NotificationDto.TableStatusUpdateDto)?.let { updates += it }
        }
        return updates
    }

    @Test
    fun `a failing voucher insert sends no signature, notification or ticket`() =
        testDbApp(
            setupData = { db ->
                val fixture = VoucherSaleFixture.seed(db.seed)
                val sessionId =
                    db.seed.tableWithSession("TV3").sessionId
                db.printVoucherCategory()
                val signing = RecordingSaleSigning(GlobalContext.get().get())
                val printer = RecordingOrderPrinter(GlobalContext.get().get())
                val orders = OrderServiceRig.orderService(signing = signing, printer = printer, config = PrintingEnabledConfig)
                val real = GlobalContext.get().get<VoucherRepository>()
                val refusing =
                    object : VoucherRepository by real {
                        override fun create(voucher: NewVoucher): VoucherRecord = throw IllegalStateException("voucher insert refused")
                    }
                val observer = Channel<OutgoingFrame>(Channel.UNLIMITED)

                val failure =
                    runBlocking {
                        NotificationHub.addSseConnection(connectionId = "tv-obs", employeeId = "tv-obs", outgoing = observer)
                        val failure =
                            runCatching {
                                VoucherSaleFixture
                                    .voucherService(vouchers = refusing, orders = orders)
                                    .createVoucher(fixture.employeeId, VoucherSaleFixture.DEVICE_ID, sale(sessionId), seller)
                            }.exceptionOrNull()
                        // Printing is detached: give a launched ticket the time to arrive.
                        delay(500)
                        failure
                    }

                assertTrue(failure is IllegalStateException && failure.message == "voucher insert refused", "the insert's failure is rethrown; got $failure")
                assertEquals(emptyList(), signing.requests.toList(), "no AVBestellung was signed for the rolled-back order")
                assertEquals(emptyList(), observer.tableUpdates(), "no table card was sent for the rolled-back order")
                assertEquals(emptyList(), printer.tickets.toList(), "no kitchen ticket was printed for the rolled-back order")
                assertEquals(0L, db.count("t_order_item"), "the order line rolled back")
            },
        ) { _, _ -> }

    @Test
    fun `FAIL mode cancels the order and invalidates the voucher`() =
        testDbApp(
            setupData = { db ->
                val fixture = VoucherSaleFixture.seed(db.seed)
                val sessionId =
                    db.seed.tableWithSession("TV4").sessionId
                val signing =
                    RecordingSaleSigning(GlobalContext.get().get()) {
                        SaleSigningAttempt(
                            transaction = null,
                            status = TseSigningStatus.FAILED,
                            enqueue = false,
                            rethrow = PosException(PosErrorCode.TSE_SIGNING_FAILED, HttpStatusCode.ServiceUnavailable, "device unreachable"),
                            lateReason = null,
                            lateReasonText = null,
                        )
                    }
                val orders = OrderServiceRig.orderService(signing = signing)

                val failure =
                    runBlocking {
                        runCatching {
                            VoucherSaleFixture
                                .voucherService(orders = orders)
                                .createVoucher(fixture.employeeId, VoucherSaleFixture.DEVICE_ID, sale(sessionId), seller)
                        }.exceptionOrNull()
                    }

                assertTrue(failure is PosException && failure.code == PosErrorCode.TSE_SIGNING_FAILED, "FAIL mode rejects the sale; got $failure")
                assertEquals(1, signing.requests.size, "the order was signed once, after its commit")
                assertEquals(OrderStatus.CANCELLED.name, db.orderStatus(), "the committed order is cancelled")
                val voucher = db.voucher()
                assertEquals(VoucherStatus.INVALIDATED.name, voucher["status"], "the cancelled order's voucher is not redeemable")
                assertEquals(VoucherInvalidationSource.ORDER_CANCELLED.name, voucher["invalidation_source"])
                assertEquals(db.lineId(), voucher.long("order_item_id"))
            },
        ) { _, _ -> }

    /** FAIL mode: the signing fails and the order is cancelled (503 `TSE_SIGNING_FAILED`). */
    private fun failMode() =
        RecordingSaleSigning(GlobalContext.get().get()) {
            SaleSigningAttempt(
                transaction = null,
                status = TseSigningStatus.FAILED,
                enqueue = false,
                rethrow = PosException(PosErrorCode.TSE_SIGNING_FAILED, HttpStatusCode.ServiceUnavailable, "device unreachable"),
                lateReason = null,
                lateReasonText = null,
            )
        }

    @Test
    fun `a retryable failure after the commit does not replay the sale`() =
        testDbApp(
            setupData = { db ->
                val fixture = VoucherSaleFixture.seed(db.seed)
                val sessionId =
                    db.seed.tableWithSession("TV5").sessionId
                val attempts = AtomicInteger()
                // The first signing attempt fails with what the sale's retry treats as a serialization failure,
                // after the order and the voucher committed; a replay would sign (and sell) a second time.
                val signing =
                    RecordingSaleSigning(GlobalContext.get().get()) {
                        if (attempts.incrementAndGet() == 1) throw SQLException("could not serialize access due to concurrent update")
                        RecordingSaleSigning.UNSIGNED
                    }
                val orders = OrderServiceRig.orderService(signing = signing)

                val failure =
                    runBlocking {
                        runCatching {
                            VoucherSaleFixture
                                .voucherService(orders = orders)
                                .createVoucher(fixture.employeeId, VoucherSaleFixture.DEVICE_ID, sale(sessionId), seller)
                        }.exceptionOrNull()
                    }

                assertTrue(failure is SQLException, "the post-commit failure reaches the caller instead of replaying the sale; got $failure")
                assertEquals(1, signing.requests.size, "the AVBestellung is signed once")
                assertEquals(1L, db.count("t_order"), "one order")
                assertEquals(1L, db.count("t_order_item"), "one line")
                assertEquals(1L, db.count("voucher"), "one voucher")
            },
        ) { _, _ -> }

    @Test
    fun `a failing invalidation keeps the 503 and carries the failure as suppressed`() =
        testDbApp(
            setupData = { db ->
                val fixture = VoucherSaleFixture.seed(db.seed)
                val sessionId =
                    db.seed.tableWithSession("TV6").sessionId
                val real = GlobalContext.get().get<VoucherRepository>()
                val refusing =
                    object : VoucherRepository by real {
                        override fun invalidateIfUnused(
                            id: Long,
                            reason: String,
                            source: VoucherInvalidationSource,
                        ): Boolean = throw IllegalStateException("invalidation refused")
                    }
                val ledger = VoucherLedger(refusing, db.seed.repository(), ::currentTimeStamp)

                val failure =
                    runBlocking {
                        runCatching {
                            VoucherSaleFixture
                                .voucherService(orders = OrderServiceRig.orderService(signing = failMode()), ledger = ledger)
                                .createVoucher(fixture.employeeId, VoucherSaleFixture.DEVICE_ID, sale(sessionId), seller)
                        }.exceptionOrNull()
                    }

                assertTrue(failure is PosException && failure.code == PosErrorCode.TSE_SIGNING_FAILED, "the 503 is kept; got $failure")
                assertTrue(
                    failure.suppressedExceptions.any { it is IllegalStateException && it.message == "invalidation refused" },
                    "the invalidation failure is attached as suppressed: ${failure.suppressedExceptions}",
                )
            },
        ) { _, _ -> }

    @Test
    fun `FAIL mode with a caller cancelled as the attempt starts still cancels the order and invalidates the voucher`() =
        testDbApp(
            setupData = { db ->
                val fixture = VoucherSaleFixture.seed(db.seed)
                val sessionId =
                    db.seed.tableWithSession("TV7").sessionId
                var caller: Job? = null
                val signing =
                    RecordingSaleSigning(GlobalContext.get().get()) {
                        // Cancelled before the TSE did anything; the attempt suspends, as a real TSE call does.
                        checkNotNull(caller).cancel()
                        yield()
                        SaleSigningAttempt(
                            transaction = null,
                            status = TseSigningStatus.FAILED,
                            enqueue = false,
                            rethrow = PosException(PosErrorCode.TSE_SIGNING_FAILED, HttpStatusCode.ServiceUnavailable, "device unreachable"),
                            lateReason = null,
                            lateReasonText = null,
                        )
                    }
                val service = VoucherSaleFixture.voucherService(orders = OrderServiceRig.orderService(signing = signing))

                val failure =
                    runBlocking {
                        supervisorScope {
                            val call =
                                async(start = CoroutineStart.LAZY) {
                                    service.createVoucher(fixture.employeeId, VoucherSaleFixture.DEVICE_ID, sale(sessionId), seller)
                                }
                            caller = call
                            call.start()
                            runCatching { call.await() }.exceptionOrNull()
                        }
                    }

                assertTrue(failure is CancellationException, "the cancellation reaches the caller; got $failure")
                assertEquals(1, signing.requests.size, "the order was attempted once")
                assertEquals(OrderStatus.CANCELLED.name, db.orderStatus(), "the committed order is cancelled")
                val voucher = db.voucher()
                assertEquals(VoucherStatus.INVALIDATED.name, voucher["status"], "the cancelled order's voucher is not redeemable")
                assertEquals(VoucherInvalidationSource.ORDER_CANCELLED.name, voucher["invalidation_source"])
            },
        ) { _, _ -> }
}
