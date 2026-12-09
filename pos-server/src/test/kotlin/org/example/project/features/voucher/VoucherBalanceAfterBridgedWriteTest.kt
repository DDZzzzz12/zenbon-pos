package org.example.project.features.voucher

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.constants.WellKnownLocationTypes
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.domain.dto.voucher.VoucherDto
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.product.ProductType
import org.example.project.core.domain.enums.voucher.VoucherInvalidationSource
import org.example.project.core.domain.enums.voucher.VoucherStatus
import org.example.project.core.domain.models.setup.VoucherSourceType
import org.example.project.db.Isolation
import org.example.project.db.Transactor
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.bill.data.service.BillWriteConflict
import org.example.project.features.bill.domain.service.BillService
import org.example.project.features.order.domain.service.OrderItemService
import org.example.project.features.voucher.domain.models.NewVoucher
import org.example.project.features.voucher.domain.models.VoucherDebit
import org.example.project.features.voucher.domain.repository.VoucherRepository
import org.example.project.features.voucher.domain.service.VoucherLedger
import org.example.project.features.voucher.domain.service.VoucherService
import org.example.project.money.Decimal
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.SeededRebookSales
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.decimal
import org.example.project.testutils.seed.long
import org.example.project.testutils.seed.longOrNull
import org.example.project.testutils.seed.terminal
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.testJson
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The bill path debits a voucher through `VoucherLedger` inside the bill's transaction and reads it back in the same
 * transaction for the bill response: the response, the voucher row and the redemption history all show one balance.
 * On TestDb (step 5 S4c): the engine is the native Postgres one (the name keeps the bridge era's), so the two races
 * below run on real REPEATABLE READ snapshots and row locks.
 */
@Tag("testdb")
@DisplayName("Voucher balance after a bridged debit")
class VoucherBalanceAfterBridgedWriteTest {
    private val deviceId = "voucher-bridged-write-device"

    @AfterEach
    fun resetBillNumberTracker() = BillNumberTracker.clearAll()

    private data class Fixture(
        val adminId: String,
        val sessionId: Long,
        val itemId: Long,
        val voucherTypeId: Long,
        val voucherId: Long,
    )

    /** An ACTIVE voucher [number] worth [value], stamped now, on order line [lineId]; its id. */
    private fun TestSeed.voucher(
        number: String,
        lineId: Long,
        value: String = "50.00",
    ): Long = write { repository<VoucherRepository>().create(NewVoucher(number, lineId, Decimal.parse(value))).id }

    /** A 20.00 line on an open session and a sold 50.00 voucher `G2030-0001`. */
    private fun TestSeed.seed(): Fixture {
        val admin = admin()
        val vat19 = defaultVatRates().first()
        val voucherType = paymentType("Gutschein_VBW", isCash = false, isVoucher = true)
        val tws = tableWithSession("VBW", owner = admin.id)
        val product = product(category("VBW Cat").id, "VBW Product", "VBW_P", "20.0000")
        terminal(deviceId, "TERM-VBW")
        val item = orderItem(tws.sessionId, product.id, "20.00", vat19, ItemStatus.OPEN)
        val voucher = voucher("G2030-0001", orderItem(tws.sessionId, product.id, "20.00", vat19, ItemStatus.PAID))
        return Fixture(admin.id.toString(), tws.sessionId, item, voucherType.id, voucher)
    }

    /** (remaining value, fully redeemed at) of voucher [id]. */
    private fun TestDbScope.balanceOf(id: Long): Pair<String, Any?> =
        sql.rows("SELECT remaining_value, fully_redeemed_at FROM voucher WHERE id = ?", id).single().let {
            (it.decimal("remaining_value")).toPlainString() to it["fully_redeemed_at"]
        }

    private fun ledger(): VoucherLedger = GlobalContext.get().get()

    /**
     * Waits (at most 10 s) until another backend of this database is blocked on a row lock — B's compare-and-set
     * `UPDATE` waiting on A's uncommitted change — so A commits only once B's snapshot provably predates the commit.
     * Replaces the H2 era's fixed 300 ms sleep, which let a slow B start after A's commit and run once.
     */
    private fun TestDbScope.awaitBlockedWriter() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (sql.long("SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() AND wait_event_type = 'Lock'") == 0L) {
            check(System.nanoTime() < deadline) { "B never waited on A's row lock" }
            Thread.sleep(20)
        }
    }

    /** [block] as the bill path runs a voucher write: one REPEATABLE READ write transaction, re-run on a serialization failure. */
    private suspend fun <T> billShaped(block: () -> T): T =
        BillWriteConflict.retrying(
            "voucher race",
        ) { GlobalContext.get().get<Transactor>().run(write = true, isolation = Isolation.REPEATABLE_READ, block = block) }

    @Test
    fun `a bill paid 20 from a 50 voucher reads 30 in the response, the row and the history`() {
        var response: BillDto.BillResponseDto? = null
        var voucherId = 0L
        testDbApp(
            setupData = { db ->
                val f = db.seed.seed()
                voucherId = f.voucherId
                response =
                    runBlocking {
                        GlobalContext.get().get<BillService>().createBill(
                            employeeId = f.adminId,
                            deviceId = deviceId,
                            request =
                                BillDto.CreateBillRequestDto(
                                    tableSessionId = f.sessionId,
                                    orderItems = listOf(f.itemId),
                                    billAmount = "20.00",
                                    tips = "0.00",
                                    payments = listOf(PaymentDto.PaymentRequest(amount = "20", paymentTypeId = f.voucherTypeId)),
                                    // Unpadded on purpose: the response must carry the stored scale.
                                    voucherRedeem = listOf(VoucherDto.RedeemVoucherRequestDto("G2030-0001", "20", VoucherSourceType.INTERNAL)),
                                ),
                        )
                    }
            },
        ) { client, db ->
            val redeem = response!!.voucherRedeem!!.single()
            assertEquals("30.00", redeem.remainingValue, "the in-transaction response must read the debited balance")
            assertEquals("20.00", redeem.redeemedAmount)

            val (remaining, fullyRedeemedAt) = db.balanceOf(voucherId)
            assertEquals("30.00", remaining)
            assertNull(fullyRedeemedAt)

            val token = TestAuthHelper.loginAsAdmin(client)
            val body = client.get("/api/vouchers/number/G2030-0001/redemption-history") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, body.status, body.bodyAsText())
            val history = testJson.decodeFromString<VoucherDto.VoucherRedemptionHistoryDto>(body.bodyAsText())
            val entry = history.redemptions.single()
            assertEquals("30.00", entry.remainingValueAfter)
            assertEquals("20.00", entry.redeemedAmount)
        }
    }

    /**
     * Two bill-shaped REPEATABLE READ transactions debit 30.00 from one 50.00 voucher at once. B's snapshot predates
     * A's commit, so its compare-and-set cannot miss and re-read the same stale balance ten times: B's `UPDATE` waits on
     * A's row lock and, once A commits, Postgres rejects it as a concurrent update (SQLState 40001); the bill's
     * `BillWriteConflict.retrying` runs it again on a fresh snapshot, and the second run sees 20.00 and refuses.
     */
    @Test
    fun `under REPEATABLE_READ the loser is rejected and retried, never overdrawn`() =
        testDbApp(
            setupData = { db ->
                val f = db.seed.seed()
                val ledger = ledger()
                val amount = Decimal.parse("30.00")
                val aDebited = CountDownLatch(1)
                val bStarted = CountDownLatch(1)
                val runsOfB = AtomicInteger()

                val (a, b) =
                    runBlocking {
                        val a =
                            async(Dispatchers.IO) {
                                runCatching {
                                    billShaped {
                                        val debit = ledger.debit(f.voucherId, amount)
                                        aDebited.countDown()
                                        check(bStarted.await(10, TimeUnit.SECONDS)) { "B never started" }
                                        db.awaitBlockedWriter()
                                        debit
                                    }
                                }.also { aDebited.countDown() }
                            }
                        val b =
                            async(Dispatchers.IO) {
                                check(aDebited.await(10, TimeUnit.SECONDS)) { "A never debited" }
                                bStarted.countDown()
                                runCatching {
                                    billShaped {
                                        runsOfB.incrementAndGet()
                                        ledger.debit(f.voucherId, amount)
                                    }
                                }
                            }
                        a.await() to b.await()
                    }

                assertIs<VoucherDebit.Debited>(a.getOrThrow())
                val loser = assertIs<VoucherDebit.Insufficient>(b.getOrThrow())
                assertEquals("20.00", loser.remaining.toPlainString())
                assertTrue(runsOfB.get() >= 2, "B's first run must have been rejected, ran ${runsOfB.get()} time(s)")
                assertEquals("20.00", db.balanceOf(f.voucherId).first)
            },
        ) { _, _ -> }

    // ------------------------------------------------------------------------------------------
    // Storno, rebook, invalidation: the other writers of a voucher row, all through VoucherLedger
    // ------------------------------------------------------------------------------------------

    private val saleDeviceId = "voucher-bridged-sale-device"

    /** An ACTIVE internal voucher [number] worth 50.00 on a (paid) sale line of its own; returns its id. */
    private fun TestSeed.seedVoucher(number: String): Long {
        val tws = tableWithSession("VS${number.takeLast(4)}")
        val product = product(category("VS Cat $number").id, "Gutschein $number", "VS_$number", "50.00")
        val vat = defaultVatRates().first()
        return voucher(number, orderItem(tws.sessionId, product.id, "50.00", vat, ItemStatus.PAID))
    }

    private fun internal(
        number: String,
        amount: String,
    ) = VoucherDto.RedeemVoucherRequestDto(voucherNumber = number, redeemedAmount = amount, voucherSource = VoucherSourceType.INTERNAL)

    /** A 20.00 sale paid 20.00 from voucher [number]. */
    private fun SeededRebookSales.saleOn(number: String): SeededRebookSales.Sale =
        closeSale(SeededRebookSales.Tender.VOUCHER, items = listOf("20.00" to 0), voucherRedeem = listOf(internal(number, "20.00")))

    /** (id, bill number) of the reverse bill of [billId]. */
    private fun TestDbScope.reverseBillOf(billId: Long): Pair<Long, String> =
        sql.rows("SELECT id, bill_number FROM bill WHERE deleted_bill_id = ?", billId).single().let { it.long("id") to it["bill_number"] as String }

    /** (redeem amount, reversed-by bill id) of every redemption of [voucherId], by id. */
    private fun TestDbScope.redemptionsOf(voucherId: Long): List<Pair<String, Long?>> =
        sql.rows("SELECT redeem_amount, reversed_by_bill_id FROM voucher_redeem WHERE voucher_id = ? ORDER BY id", voucherId).map {
            (it.decimal("redeem_amount")).toPlainString() to it.longOrNull("reversed_by_bill_id")
        }

    @Test
    fun `a Storno of the 20 bill restores 50 and stamps the redemption reversed`() =
        testDbApp { _, db ->
            val sales = SeededRebookSales(db.seed, saleDeviceId)
            val voucherId = db.seed.seedVoucher("G2030-0101")
            val sale = sales.saleOn("G2030-0101")
            assertEquals("30.00", db.balanceOf(voucherId).first)

            sales.storno(sale)

            val (reverseId, reverseNumber) = db.reverseBillOf(sale.billId)
            val (remaining, fullyRedeemedAt) = db.balanceOf(voucherId)
            assertEquals("50.00", remaining)
            assertNull(fullyRedeemedAt)
            assertEquals(listOf("20.00" to reverseId), db.redemptionsOf(voucherId))

            val listed =
                runBlocking {
                    GlobalContext.get().get<VoucherService>().getVouchersRedeemedInRange(
                        startDate = "2000-01-01T00:00:00",
                        endDate = "2100-01-01T00:00:00",
                        employeeId = sale.closerId,
                        seesEveryone = true,
                    )
                }.single { it.voucherNumber == "G2030-0101" }
            assertEquals(reverseNumber, listed.reversedByBillNumber)
            assertEquals("50.00", listed.remainingValue)
        }

    @Test
    fun `a rebook from 20 to 30 on the same voucher leaves 20 with one reversed and one standing redemption`() =
        testDbApp { _, db ->
            val sales = SeededRebookSales(db.seed, saleDeviceId)
            val voucherId = db.seed.seedVoucher("G2030-0102")
            val sale = sales.saleOn("G2030-0102")

            val rebooked =
                sales.rebook(
                    sale,
                    BillDto.RebookRequestDto(
                        payments = listOf(PaymentDto.PaymentRequest(amount = "30.00", paymentTypeId = sale.voucherTypeId)),
                        voucherRedeem = listOf(internal("G2030-0102", "30.00")),
                        tips = "10.00",
                    ),
                )

            val (reverseId, _) = db.reverseBillOf(sale.billId)
            assertEquals("20.00", db.balanceOf(voucherId).first)
            assertEquals(listOf("20.00" to reverseId, "30.00" to null), db.redemptionsOf(voucherId))
            assertEquals("20.00", rebooked.voucherRedeem!!.single().remainingValue, "the rebook response reads the stored balance")
        }

    @Test
    fun `a Storno of a counter voucher sale invalidates the sold voucher`() =
        testDbApp { _, db ->
            val (employeeId, cashTypeId) = db.seed.seedCounterSale()
            val voucherService = GlobalContext.get().get<VoucherService>()
            val sold =
                runBlocking {
                    voucherService.createVoucher(
                        employeeId = employeeId,
                        deviceId = deviceId,
                        request = VoucherDto.CreateVoucherRequestDto(sessionId = null, originalValue = "25.00", paymentTypeId = cashTypeId),
                        actorCapabilities = emptySet(),
                    )
                }
            val billId = checkNotNull(sold.billId)

            runBlocking { GlobalContext.get().get<BillService>().deleteBill(employeeId, deviceId, billId.toString(), "Kunde will nicht") }

            val (_, reverseNumber) = db.reverseBillOf(billId)
            val voucher = db.invalidationOf("voucher_number", sold.voucherNumber)
            assertEquals(VoucherStatus.INVALIDATED.name, voucher["status"])
            assertEquals("Storno: $reverseNumber", voucher["invalidation_reason"])
            assertEquals(VoucherInvalidationSource.BILL_STORNO.name, voucher["invalidation_source"])
            assertEquals("0.00", (voucher.decimal("remaining_value")).toPlainString())
            assertTrue(voucher["invalidated_at"] != null)
        }

    /** Status, invalidation reason, source, time and balance of the voucher whose [column] is [value]. */
    private fun TestDbScope.invalidationOf(
        column: String,
        value: Any,
    ): Map<String, Any?> =
        sql
            .rows(
                "SELECT status, invalidation_reason, invalidation_source, invalidated_at, remaining_value FROM voucher WHERE $column = ?",
                value,
            ).single()

    @Test
    fun `cancelling a VOU order line invalidates its voucher`() =
        testDbApp { _, db ->
            val admin = db.seed.admin()
            val vat = db.seed.defaultVatRates().first()
            val tws = db.seed.tableWithSession("VBW-C")
            val vou = db.seed.product(db.seed.category("VBW-C Cat").id, "Gutschein", "VOU", "0.0000")
            db.seed.terminal(deviceId, "TERM-VBW-C")
            val itemId = db.seed.orderItem(tws.sessionId, vou.id, "50.00", vat, ItemStatus.OPEN)
            val voucherId = db.seed.voucher("G2030-0103", itemId)

            runBlocking {
                GlobalContext.get().get<OrderItemService>().cancelOrderItems(
                    item = listOf(itemId),
                    employeeId = admin.id.toString(),
                    deviceId = deviceId,
                    reason = "falsch gebucht",
                    sourceTableId = tws.tableId,
                )
            }

            val voucher = db.invalidationOf("id", voucherId)
            assertEquals(VoucherStatus.INVALIDATED.name, voucher["status"])
            assertEquals("Order cancelled: falsch gebucht", voucher["invalidation_reason"])
            assertEquals(VoucherInvalidationSource.ORDER_CANCELLED.name, voucher["invalidation_source"])
            assertEquals("0.00", (voucher.decimal("remaining_value")).toPlainString())
        }

    /**
     * A Storno restore and another till's redemption on one voucher at once, both bill-shaped REPEATABLE READ
     * transactions: A credits 20.00 back onto a 30.00 balance and holds its transaction open, B debits 10.00. B's
     * snapshot predates A's commit, so Postgres rejects its `UPDATE` (40001) once A commits, it runs again on a fresh
     * snapshot and lands on the serial result, 40.00; B's run count proves the conflict happened.
     */
    @Test
    fun `a concurrent Storno restore and redemption end on the serial balance`() =
        testDbApp(
            setupData = { db ->
                val f = db.seed.seed()
                db.seed.write {
                    check(db.seed.repository<VoucherRepository>().compareAndSetBalance(f.voucherId, Decimal.parse("50.00"), Decimal.parse("30.00"), null))
                }
                val ledger = ledger()
                val aCredited = CountDownLatch(1)
                val bStarted = CountDownLatch(1)
                val runsOfB = AtomicInteger()

                val (a, b) =
                    runBlocking {
                        val a =
                            async(Dispatchers.IO) {
                                runCatching {
                                    billShaped {
                                        val credited = ledger.credit(f.voucherId, Decimal.parse("20.00"))
                                        aCredited.countDown()
                                        check(bStarted.await(10, TimeUnit.SECONDS)) { "B never started" }
                                        db.awaitBlockedWriter()
                                        credited
                                    }
                                }.also { aCredited.countDown() }
                            }
                        val b =
                            async(Dispatchers.IO) {
                                check(aCredited.await(10, TimeUnit.SECONDS)) { "A never credited" }
                                bStarted.countDown()
                                runCatching {
                                    billShaped {
                                        runsOfB.incrementAndGet()
                                        ledger.debit(f.voucherId, Decimal.parse("10.00"))
                                    }
                                }
                            }
                        a.await() to b.await()
                    }

                assertEquals("50.00", a.getOrThrow()!!.remainingValue.toPlainString())
                assertIs<VoucherDebit.Debited>(b.getOrThrow())
                assertTrue(runsOfB.get() >= 2, "B's first run must have been rejected, ran ${runsOfB.get()} time(s)")
                assertEquals("40.00", db.balanceOf(f.voucherId).first)
            },
        ) { _, _ -> }

    /** Admin, VAT rates incl. class "C", a cash tender, the VOUCHER table and article, feature on; returns (admin id, cash id). */
    private fun TestSeed.seedCounterSale(): Pair<String, Long> {
        val admin = admin(employeeNumber = "VBW_ADM", username = "vbw_adm")
        defaultVatRates()
        vat("C", "Zero", "0.0000")
        terminal(deviceId, "TERM-VBW-S")
        val cash = paymentType("Cash_VBW", isCash = true)
        val category = category("VOUCHER")
        table("VOUCHER", seats = 0, locationTypeId = WellKnownLocationTypes.VOUCHER)
        product(category.id, name = "Gutschein", productNumber = "VOU", price = "0.0000", productType = ProductType.VOUCHER)
        VoucherSaleFixture.enableVoucherFeature(this)
        return admin.id.toString() to cash.id
    }
}
