package org.example.project.features.bill

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.domain.dto.voucher.VoucherDto
import org.example.project.core.domain.dto.websocket.NotificationDto
import org.example.project.core.domain.enums.employee.EmployeeRole
import org.example.project.core.domain.enums.rTable.TableStatus
import org.example.project.core.domain.models.setup.VoucherSourceType
import org.example.project.core.websocket.NotificationHub
import org.example.project.core.websocket.OutgoingFrame
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.bill.domain.models.BillOwnLinks
import org.example.project.features.bill.domain.models.BillRecord
import org.example.project.features.bill.domain.repository.BillRepository
import org.example.project.features.bill.domain.service.SaleSigningGateway
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.order.RecordingSaleSigning
import org.example.project.features.voucher.domain.models.NewVoucherRedeem
import org.example.project.features.voucher.domain.models.VoucherRedeemRecord
import org.example.project.features.voucher.domain.repository.VoucherRedeemRepository
import org.example.project.features.voucher.domain.repository.VoucherRepository
import org.example.project.features.voucher.domain.service.VoucherLedger
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.fiscalTerminal
import org.example.project.testutils.seed.sales.orderLine
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A sale's table card (the SSE `table_status_update`) is sent only after the sale committed. A sale that fails after
 * its writes rolls them back, so a card it sent would announce a state that never existed (the floor plan shows the
 * table free while the session is still open). A completing sale sends one card (FREE, the biller, not training), a
 * partial one sends one card (OCCUPIED, the session owner, the session's training flag).
 */
@Tag("testdb")
@DisplayName("createBill sends its table card after the commit")
class BillCardAfterCommitTest {
    private val deviceId = "bill-card-after-commit-device"
    private lateinit var db: TestDbScope

    @AfterEach
    fun reset() {
        BillNumberTracker.clearAll()
        NotificationHub.resetForTest()
    }

    private class Seed(
        val owner: EmployeeRecord,
        val biller: EmployeeRecord,
        val tableId: Long,
        val sessionId: Long,
        val itemIds: List<Long>,
        val cashTypeId: Long,
        val voucherTypeId: Long,
    )

    /** A session owned by a cashier with [items] OPEN 10.00 lines, billed by a manager; both in [training]. */
    private fun seed(
        items: Int,
        training: Boolean = false,
    ): Seed {
        val s = db.seed
        val owner = s.employee(EmployeeRole.CASHIER, "BCAC_OWN", "bcac_own", trainingMode = training)
        val biller = s.employee(EmployeeRole.MANAGER, "BCAC_BIL", "bcac_bil", trainingMode = training)
        val vat = s.defaultVatRates().first()
        val cash = s.paymentType("BCAC_Cash", isCash = true)
        val voucher = s.paymentType("BCAC_Voucher", isCash = false, isVoucher = true)
        s.fiscalTerminal(deviceId, "TERM-BCAC")
        val tws = s.tableWithSession("BCAC1", owner = owner.id, training = training)
        val category = s.category("BCAC_Cat")
        val product = s.product(category.id, "BCAC_Prod", "BCAC_P", "10.0000")
        val ids = (1..items).map { s.orderLine(tws.sessionId, product.id, vat, "10.00") }
        return Seed(owner, biller, tws.tableId, tws.sessionId, ids, cash.id, voucher.id)
    }

    private fun cashSale(
        seed: Seed,
        items: List<Long>,
    ) = BillDto.CreateBillRequestDto(
        tableSessionId = seed.sessionId,
        orderItems = items,
        billAmount = "${10 * items.size}.00",
        tips = "0.00",
        payments = listOf(PaymentDto.PaymentRequest("${10 * items.size}.00", seed.cashTypeId)),
    )

    /** Runs [call] with an SSE observer connected and returns the table cards it saw, in order. */
    private fun cardsDuring(call: suspend () -> Unit): Pair<List<NotificationDto.TableStatusUpdateDto>, Throwable?> =
        runBlocking {
            val out = Channel<OutgoingFrame>(Channel.UNLIMITED)
            NotificationHub.addSseConnection(connectionId = "bcac-obs", employeeId = "obs", outgoing = out)
            val failure = runCatching { call() }.exceptionOrNull()
            val cards =
                buildList {
                    while (true) {
                        val frame = out.tryReceive().getOrNull() ?: break
                        val message = (frame as? OutgoingFrame.Event)?.event?.message
                        if (message is NotificationDto.TableStatusUpdateDto) add(message)
                    }
                }
            cards to failure
        }

    /** Fails every redemption write; the sale has written its bill, lines and payments by then. */
    private class FailingRedemptions(
        delegate: VoucherRedeemRepository,
    ) : VoucherRedeemRepository by delegate {
        override fun create(redeem: NewVoucherRedeem): VoucherRedeemRecord = throw IllegalStateException("redemption store unavailable (test)")
    }

    /**
     * Fails the first read of a bill row the sale makes after its writes — the re-read the signing payload is built
     * from, or (before the move) the relation read of the in-transaction response — then delegates.
     */
    private class FailingFirstBillRead(
        private val delegate: BillRepository,
    ) : BillRepository by delegate {
        private var failed = false

        private fun failOnce() {
            if (failed) return
            failed = true
            throw IllegalStateException("bill read failed (test)")
        }

        override fun findRecord(id: Long): BillRecord? {
            failOnce()
            return delegate.findRecord(id)
        }

        override fun ownLinks(ids: Collection<Long>): List<BillOwnLinks> {
            failOnce()
            return delegate.ownLinks(ids)
        }
    }

    private fun bills(): Long = db.sql.long("SELECT count(*) FROM bill")

    @Test
    fun `a sale whose redemption fails after its writes sends no table card`() =
        testDbApp(
            setupData = { scope ->
                db = scope
                val seed = seed(items = 1)
                val ledger =
                    VoucherLedger(
                        GlobalContext.get().get<VoucherRepository>(),
                        FailingRedemptions(GlobalContext.get().get<VoucherRedeemRepository>()),
                        ::currentTimeStamp,
                    )
                val service = BillServiceRig.billService(mapOf(VoucherLedger::class.java to ledger))
                val request =
                    BillDto.CreateBillRequestDto(
                        tableSessionId = seed.sessionId,
                        orderItems = seed.itemIds,
                        billAmount = "10.00",
                        tips = "0.00",
                        payments = listOf(PaymentDto.PaymentRequest("10.00", seed.voucherTypeId)),
                        voucherRedeem = listOf(VoucherDto.RedeemVoucherRequestDto("EXT-BCAC-1", "10.00", VoucherSourceType.EXTERNAL)),
                    )

                val (cards, failure) =
                    cardsDuring {
                        service.createBill(
                            seed.biller.id
                                .toString(),
                            deviceId,
                            request,
                        )
                    }

                assertTrue(failure is IllegalStateException, "the sale fails; got $failure")
                assertEquals(0L, bills(), "the sale rolled back")
                assertEquals(emptyList(), cards, "a rolled-back sale announces nothing")
            },
        ) { _, _ -> }

    @Test
    fun `a sale that fails after its completion was written sends no table card`() =
        testDbApp(
            setupData = { scope ->
                db = scope
                val seed = seed(items = 1)
                val service = BillServiceRig.billService(mapOf(BillRepository::class.java to FailingFirstBillRead(GlobalContext.get().get())))

                val (cards, failure) =
                    cardsDuring {
                        service.createBill(
                            seed.biller.id
                                .toString(),
                            deviceId,
                            cashSale(seed, seed.itemIds),
                        )
                    }

                assertTrue(failure is IllegalStateException, "the sale fails; got $failure")
                assertEquals(0L, bills(), "the sale rolled back")
                assertEquals(emptyList(), cards, "a rolled-back sale announces nothing")
            },
        ) { _, _ -> }

    @Test
    fun `a completing sale sends one card after the commit, FREE, naming the biller, not training`() =
        testDbApp(
            setupData = { scope ->
                db = scope
                val seed = seed(items = 1, training = true)
                var billsAtSigning = -1L
                val signing =
                    RecordingSaleSigning(GlobalContext.get().get()) {
                        billsAtSigning = bills()
                        RecordingSaleSigning.UNSIGNED
                    }
                val service = BillServiceRig.billService(mapOf(SaleSigningGateway::class.java to signing))

                val (cards, failure) =
                    cardsDuring {
                        service.createBill(
                            seed.biller.id
                                .toString(),
                            deviceId,
                            cashSale(seed, seed.itemIds),
                        )
                    }

                assertEquals(null, failure)
                assertEquals(1L, billsAtSigning, "the sale committed before it was signed")
                val card = cards.single()
                assertEquals(seed.tableId, card.tableId)
                assertEquals(TableStatus.FREE.toString(), card.status)
                assertEquals("BCAC_BIL", card.employeeNumber, "the completion card names the biller")
                assertEquals(false, card.isTraining, "a completion card carries no training flag")
                assertEquals(seed.sessionId, card.sessionId)
            },
        ) { _, _ -> }

    @Test
    fun `a partial sale sends one card, OCCUPIED, naming the session owner, with the session's training flag`() =
        testDbApp(
            setupData = { scope ->
                db = scope
                val seed = seed(items = 2, training = true)
                val service = BillServiceRig.billService()

                val (cards, failure) =
                    cardsDuring {
                        service.createBill(
                            seed.biller.id
                                .toString(),
                            deviceId,
                            cashSale(seed, seed.itemIds.take(1)),
                        )
                    }

                assertEquals(null, failure)
                val card = cards.single()
                assertEquals(seed.tableId, card.tableId)
                assertEquals(TableStatus.OCCUPIED.toString(), card.status)
                assertEquals("BCAC_OWN", card.employeeNumber, "the partial card names the session owner")
                assertEquals(true, card.isTraining, "the partial card carries the session's training flag")
                assertEquals(seed.sessionId, card.sessionId)
                assertEquals("10.00", card.openAmount, "the open amount is the line still open")
            },
        ) { _, _ -> }
}
