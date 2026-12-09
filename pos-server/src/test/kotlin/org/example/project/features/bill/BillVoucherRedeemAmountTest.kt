package org.example.project.features.bill

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.domain.dto.voucher.VoucherDto
import org.example.project.core.domain.models.setup.VoucherSourceType
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.bill.domain.service.BillService
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.decimal
import org.example.project.testutils.seed.decimalOrNull
import org.example.project.testutils.seed.sales.orderLine
import org.example.project.testutils.seed.terminal
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Round-3 INV-F4: a voucher redemption is ONE event carried by TWO DB columns —
 * the tender side ([org.example.project.features.payment.domain.models.Payment.amount],
 * netted into UMS_BRUTTO / transactions_vat) and the Bonpos side
 * ([org.example.project.features.voucher.domain.models.VoucherRedeem.redeemAmount],
 * emitted into lines.csv / lines_vat / businesscases). They are linked only by convention,
 * so before this guard a request pairing a 20.00 voucher payment with a 15.00 redeemedAmount
 * passed every bill guard (paid-total uses Payment.amount only) yet split the two export files.
 *
 * [org.example.project.features.bill.data.service.BillServiceImpl.redeemVoucher] is the single
 * choke point billing routes through, so the equality is enforced there.
 */
@Tag("testdb")
@DisplayName("Bill voucher redeemAmount == payment amount (INV-F4)")
class BillVoucherRedeemAmountTest {
    private val deviceId = "voucher-redeem-amount-device"

    @AfterEach
    fun resetBillNumberTracker() = BillNumberTracker.clearAll()

    /**
     * Seeds a one-item (20.00 @ 19%) session paid by a single voucher tender of [paymentAmount],
     * with the redemption DTO carrying [redeemedAmount], then closes it through the real service.
     * Returns the created bill id.
     */
    private fun TestSeed.runVoucherBill(
        paymentAmount: String,
        redeemedAmount: String,
    ): Long {
        val admin = admin(employeeNumber = "VRA_ADM", username = "vra_adm")
        val vats = defaultVatRates()
        val vat19 = vats.first()
        val voucherTender = paymentType("Voucher_VRA", isCash = false, isVoucher = true)
        val tws = tableWithSession("VRA", owner = admin.id)
        val category = category("VRA Cat")
        val product = product(category.id, "VRA Product", "VRA_P", "20.0000")
        terminal(deviceId, "TERM-VOUCHER-REDEEM")
        val itemId = orderLine(tws.sessionId, product.id, vat19, "20.00")

        val billService = GlobalContext.get().get<BillService>()
        return runBlocking {
            billService
                .createBill(
                    employeeId = admin.id.toString(),
                    deviceId = deviceId,
                    request =
                        BillDto.CreateBillRequestDto(
                            tableSessionId = tws.sessionId,
                            orderItems = listOf(itemId),
                            billAmount = "20.00",
                            tips = "0.00",
                            payments =
                                listOf(
                                    PaymentDto.PaymentRequest(amount = paymentAmount, paymentTypeId = voucherTender.id),
                                ),
                            // EXTERNAL source: no internal Voucher row lookup, so the test isolates the
                            // redeemedAmount == payment.amount guard from balance/lookup concerns.
                            voucherRedeem =
                                listOf(
                                    VoucherDto.RedeemVoucherRequestDto(
                                        voucherNumber = "EXT-VRA-1",
                                        redeemedAmount = redeemedAmount,
                                        voucherSource = VoucherSourceType.EXTERNAL,
                                    ),
                                ),
                        ),
                ).billId
        }
    }

    @Test
    fun `voucher redeemedAmount diverging from the payment amount is rejected as 422`() =
        testDbApp(
            setupData = { db ->
                val ex =
                    assertFailsWith<PosException> {
                        // 20.00 voucher tender, but the redemption claims only 15.00 — this splits
                        // UMS_BRUTTO (nets 20.00) from lines.csv / businesscases (emit 15.00).
                        db.seed.runVoucherBill(paymentAmount = "20.00", redeemedAmount = "15.00")
                    }
                assertEquals(
                    HttpStatusCode.UnprocessableEntity,
                    ex.httpStatus,
                    "divergent voucher amounts must be a 422 semantic mismatch; got ${ex.httpStatus}",
                )
                assertTrue(
                    ex.message?.contains("15.00") == true && ex.message?.contains("20.00") == true,
                    "message must name both the redeemedAmount (15.00) and the payment amount (20.00); " +
                        "got: ${ex.message}",
                )
            },
        ) { _, _ -> }

    @Test
    fun `voucher redeemedAmount equal to the payment amount succeeds`() =
        testDbApp(
            setupData = { db ->
                val billId = db.seed.runVoucherBill(paymentAmount = "20.00", redeemedAmount = "20.00")

                val voucherPayment =
                    db.sql
                        .rows(
                            "SELECT p.id, p.amount FROM payment p JOIN payment_type t ON t.id = p.payment_type_id WHERE p.bill_id = ? AND t.is_voucher",
                            billId,
                        ).single()
                val paymentAmount = voucherPayment.decimal("amount")
                val redeemAmount =
                    db.sql
                        .rows("SELECT redeem_amount FROM voucher_redeem WHERE payment_id = ?", voucherPayment["id"])
                        .singleOrNull()
                        ?.decimalOrNull("redeem_amount") ?: error("expected a VoucherRedeem linked to the voucher payment")
                assertEquals(
                    0,
                    redeemAmount.compareTo(paymentAmount),
                    "happy path: VoucherRedeem.redeemAmount ($redeemAmount) must equal Payment.amount ($paymentAmount)",
                )
                assertEquals(
                    0,
                    redeemAmount.compareTo(BigDecimal("20.00")),
                    "sanity: redeemAmount should be 20.00; got $redeemAmount",
                )
            },
        ) { _, _ -> }
}
