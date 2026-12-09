package org.example.project.features.voucher

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.constants.WellKnownLocationTypes
import org.example.project.core.domain.dto.voucher.VoucherDto
import org.example.project.core.domain.enums.product.ProductType
import org.example.project.core.domain.enums.tse.ProcessType
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.voucher.domain.service.VoucherService
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.bool
import org.example.project.testutils.seed.decimal
import org.example.project.testutils.seed.long
import org.example.project.testutils.seed.longOrNull
import org.example.project.testutils.seed.terminal
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Guards the counter voucher sale (`sessionId = null`) after the quick-sale removal.
 *
 * The sale used to run through `startQuickSaleTse` → TSE StartTransaction →
 * `createQuickSaleBill` → TSE FinishTransaction. That was the ONLY caller of the TSE two-step
 * API and therefore the only way a Vorgang could be abandoned after Transaktionsbeginn — the
 * `AVBelegabbruch` case of DSFinV-K Anhang B p. 46, which the DSFinV-K export has no producer
 * for. It now settles through `BillService.createBill`, which signs atomically via quickSign.
 *
 * Three properties are pinned, because all three are silent if they regress:
 *
 * 1. **Exactly ONE Kassenbeleg-V1 Vorgang.** Routing the sale through `OrderService.createOrder`
 *    would have been the smaller diff but would emit a second, spurious `Bestellung-V1`
 *    transaction per voucher — burning TSE signature counter for a Vorgang that never existed
 *    before. The line is therefore attached straight to the session with `order = null`.
 * 2. **`finalPrice` leaves the price computation at 2dp** (carried finding C3). A voucher value
 *    is operator-supplied and `OrderItemTable.finalPrice` is `decimal(19,4)`, so an unrounded
 *    sub-cent would reach `BillVatDetail` verbatim, where `ZBonServiceImpl` converts each VAT
 *    group independently and can round up against an exact-cent payment — a permanent Anhang I
 *    p. 116 violation in the WORM record.
 * 3. **The virtual VOUCHER session does not leak.** It is completed by the bill, so the next
 *    counter sale opens a fresh one instead of inheriting an OPEN item.
 *
 * On TestDb (step 5 S4c): rows through the repositories, reads through `TestSql`.
 */
@Tag("testdb")
@DisplayName("Counter voucher sale (post quick-sale removal)")
class CounterVoucherSaleTest {
    private val deviceId = "counter-voucher-device"

    @AfterEach
    fun resetBillNumberTracker() = BillNumberTracker.clearAll()

    private data class CounterFixture(
        val employeeId: String,
        val cashPaymentTypeId: Long,
    )

    /**
     * Admin, VAT rates incl. the 0 % class "C", a cash tender, the VOUCHER table + article, feature on.
     *
     * The counter sale needs `VOUCHER_CONFIG.enabled == true`, and this test says so itself: `ShopConfigurationManager`
     * is a process-wide singleton whose cache is not reset between tests, so a neighbour that stored `enabled = false`
     * (`VoucherFeatureGateTest`) would otherwise decide it. Seeding a shop, writing the setting and forcing a refresh
     * makes the precondition explicit instead of inherited.
     */
    private fun TestSeed.seedCounterFixture(): CounterFixture {
        val admin = admin(employeeNumber = "CV_ADM", username = "cv_adm")
        defaultVatRates() // A = 19 %, B = 7 %
        // ProductType.VOUCHER maps to VAT class "C" (0 %) — a Mehrzweckgutschein is taxed at
        // redemption, not at issue (DSFinV-K Anhang C / §3 Abs. 15 UStG).
        vat("C", "Zero", "0.0000")
        val cash = paymentType("Cash_CV", isCash = true)
        // Named "VOUCHER" on purpose: enabling the feature below provisions the backing
        // article through `ConfigurationRepository.setSetting`, which looks the product up by
        // (category "VOUCHER", type VOUCHER, number "VOU"). A differently named category would
        // make it create a SECOND "VOU" product and the service lookup would then be ambiguous.
        val category = category("VOUCHER")
        terminal(deviceId, "TERM-COUNTER-VOUCHER")

        // The virtual VOUCHER table the counter sale opens its session on.
        table("VOUCHER", seats = 0, locationTypeId = WellKnownLocationTypes.VOUCHER)

        // VoucherServiceImpl resolves the backing article by productNumber "VOU".
        product(category.id, name = "Gutschein", productNumber = "VOU", price = "0.0000", productType = ProductType.VOUCHER)

        // Switch the feature on only now: the provisioning `setSetting` performs is
        // idempotent against the fixtures seeded above.
        VoucherSaleFixture.enableVoucherFeature(this)
        return CounterFixture(admin.id.toString(), cash.id)
    }

    /** The counter line of voucher [number]: id, session, order and final price. */
    private fun TestDbScope.counterLine(number: String): Map<String, Any?> =
        sql.rows("SELECT id, table_session_id, orders_id, final_price FROM t_order_item WHERE side_notes = ?", "VOUCHER: $number").single()

    /** The one bill of session [sessionId]. */
    private fun TestDbScope.billOf(sessionId: Long): Map<String, Any?> =
        sql.rows("SELECT id, bill_amount, tips, paid_amount, tse_transaction_id FROM bill WHERE table_session = ?", sessionId).single()

    @Test
    fun `counter voucher signs exactly one Kassenbeleg and leaves no open session`() =
        testDbApp(
            setupData = { db ->
                val fixture = db.seed.seedCounterFixture()
                val voucherService = GlobalContext.get().get<VoucherService>()

                // A value with a sub-cent tail: 25.4950 must be charged as 25.49/25.50, never stored raw.
                val response =
                    runBlocking {
                        voucherService.createVoucher(
                            employeeId = fixture.employeeId,
                            deviceId = deviceId,
                            request =
                                VoucherDto.CreateVoucherRequestDto(
                                    sessionId = null,
                                    originalValue = "25.4950",
                                    paymentTypeId = fixture.cashPaymentTypeId,
                                ),
                            actorCapabilities = emptySet(),
                        )
                    }

                val orderItem = db.counterLine(response.voucherNumber)

                // (1) No parent Order -> no AVBestellung Vorgang for a counter voucher.
                assertNull(
                    orderItem["orders_id"],
                    "the counter voucher line must hang off the session directly; a parent Order " +
                        "would emit a second Bestellung-V1 TSE transaction per voucher",
                )

                // (2) finalPrice is rounded at SOURCE (C3). The column is decimal(19,4), so the
                // read-back always has scale 4 — the invariant is that the VALUE is cent-exact,
                // i.e. no significant digit below the cent. 25.4950 -> 25.50 passes; an unrounded
                // 25.4950 would strip to scale 3 and fail.
                val finalPrice = orderItem.decimal("final_price")
                assertTrue(
                    finalPrice.stripTrailingZeros().scale() <= 2,
                    "finalPrice must leave the price computation cent-exact; got $finalPrice",
                )

                val sessionId = orderItem.long("table_session_id")
                val bill = db.billOf(sessionId)
                val billId = bill.long("id")

                // (F38) The response names the bill, so the till can print the customer's receipt.
                assertEquals(billId, response.billId, "the counter sale must return the bill it was settled on")

                // Every signed VAT bucket must be cent-exact for the same reason: ZBonServiceImpl
                // converts each group independently and would round up against an exact-cent
                // payment, permanently unbalancing the WORM record (Anhang I p. 116).
                db.sql.rows("SELECT total_amount FROM bill_vat_detail WHERE bill_id = ?", billId).forEach {
                    val total = it.decimal("total_amount")
                    assertTrue(total.stripTrailingZeros().scale() <= 2, "no VAT bucket may carry a sub-cent residue; got $total")
                }

                // (3) The bill signs as a Kassenbeleg, and the session is closed behind it.
                val tseTx = bill.longOrNull("tse_transaction_id")
                if (tseTx != null) {
                    assertEquals(
                        ProcessType.KASSENBELEG_V1.value,
                        db.sql.string("SELECT process_type FROM tse_transaction WHERE id = ?", tseTx),
                        "a counter voucher is a Kassenbeleg, never a Bestellung",
                    )
                }

                val session =
                    db.sql
                        .rows(
                            "SELECT s.completed, s.session_type, l.name AS location FROM table_session s " +
                                "JOIN r_table t ON t.table_id = s.table_id JOIN location_types l ON l.id = t.location_type_id " +
                                "WHERE s.table_session_id = ?",
                            sessionId,
                        ).single()
                assertTrue(
                    session.bool("completed"),
                    "the virtual VOUCHER session must be completed by the bill, otherwise the next " +
                        "counter sale inherits this sale's OPEN item",
                )
                assertEquals(session["location"], session["session_type"], "the counter session is typed after the VOUCHER table's location type")
            },
        ) { _, _ -> }

    /**
     * T5-3: the till's voucher dialog shows *Gesamtbetrag = value + tip* and sends `tipAmount`, and the
     * service used to bill only the value — the cashier collected the tip, no bill recorded it, and the
     * drawer came up over by the tip at the cash count. The tip must ride on the bill like a table
     * bill's: `tips` set, one payment covering value + tip, the voucher itself still worth its value.
     */
    @Test
    fun `counter voucher with a tip records the tip on the bill and collects value plus tip`() =
        testDbApp(
            setupData = { db ->
                val fixture = db.seed.seedCounterFixture()
                val voucherService = GlobalContext.get().get<VoucherService>()

                val response =
                    runBlocking {
                        voucherService.createVoucher(
                            employeeId = fixture.employeeId,
                            deviceId = deviceId,
                            request =
                                VoucherDto.CreateVoucherRequestDto(
                                    sessionId = null,
                                    originalValue = "50.00",
                                    paymentTypeId = fixture.cashPaymentTypeId,
                                    tipAmount = "5.00",
                                ),
                            actorCapabilities = emptySet(),
                        )
                    }

                assertEquals(0, BigDecimal("50.00").compareTo(BigDecimal(response.originalValue)), "the voucher is worth its value, not value + tip")

                val orderItem = db.counterLine(response.voucherNumber)
                val bill = db.billOf(orderItem.long("table_session_id"))
                val billAmount = bill.decimal("bill_amount")
                val tips = bill.decimal("tips")
                val paid = bill.decimal("paid_amount")

                assertEquals(0, BigDecimal("50.00").compareTo(billAmount), "billAmount = the voucher value; got $billAmount")
                assertEquals(0, BigDecimal("5.00").compareTo(tips), "the tip must be recorded on the bill; got $tips")
                assertEquals(0, BigDecimal("55.00").compareTo(paid), "paid = value + tip; got $paid")
                val payment =
                    db.sql
                        .rows("SELECT amount FROM payment WHERE bill_id = ?", bill["id"])
                        .single()
                        .decimal("amount")
                assertEquals(0, BigDecimal("55.00").compareTo(payment), "the one cash payment covers value + tip; got $payment")
            },
        ) { _, _ -> }
}
