package org.example.project.features.bill

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.domain.dto.promotion.PromotionDto
import org.example.project.core.domain.enums.promotion.DiscountType
import org.example.project.core.domain.enums.promotion.PromotionScope
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.bill.domain.service.BillService
import org.example.project.features.bill.mapper.forSale
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.decimal
import org.example.project.testutils.seed.sales.billRepositories
import org.example.project.testutils.seed.sales.orderLine
import org.example.project.testutils.seed.sales.promotion
import org.example.project.testutils.seed.terminal
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.builder.KassenbelegInput
import org.example.project.utils.builder.ProcessDataBuilder
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A `BILL_WIDE` PERCENTAGE promotion deduction is a terminal monetary amount: rounded HALF_UP to
 * the cent when applied, like the `ITEM_SPECIFIC` one (TSER-3) and like the till.
 *
 * It used to stay at scale 4, so 10 % of 29.68 gave 2.9680 and a bill total of 26.7120 that no
 * cent-rounded tender could ever equal: `PAYMENT_TOTAL_MISMATCH`, an unpayable bill. Found while
 * seeding a QA server (2026-10-13).
 *
 * On TestDb (step 5 S4e): the bill is read with plain SQL and its Kassenbeleg built from the records
 * (`KassenbelegInput.forSale`, the path the bill signer uses) instead of the entity overload of `ProcessDataBuilder.build`.
 */
@Tag("testdb")
@DisplayName("BILL_WIDE percentage promotion rounds to the cent")
class BillWidePromotionRoundingTest {
    private val deviceId = "bill-wide-rounding-device"

    @AfterEach
    fun resetBillNumberTracker() = BillNumberTracker.clearAll()

    /** What the checks read of the stored bill. */
    private class StoredBill(
        val promotionAmount: BigDecimal,
        val deductions: List<BigDecimal>,
        val vatTotals: List<BigDecimal>,
        val kassenbeleg: String,
    )

    private fun TestDbScope.stored(billId: Long): StoredBill {
        val promotionAmount = sql.rows("SELECT promotion_amount FROM bill WHERE id = ?", billId).single().decimal("promotion_amount")
        val deductions =
            sql
                .rows(
                    "SELECT deducted_amount FROM bill_promotion WHERE bill_id = ? ORDER BY id",
                    billId,
                ).map { it.decimal("deducted_amount") }
        val vatTotals = sql.rows("SELECT total_amount FROM bill_vat_detail WHERE bill_id = ? ORDER BY id", billId).map { it.decimal("total_amount") }
        val repositories = seed.billRepositories()
        val kassenbeleg =
            seed.read {
                ProcessDataBuilder.buildKassenbeleg(
                    KassenbelegInput.forSale(
                        bill = repositories.bills.findRecord(billId)!!,
                        vat = repositories.vatDetails.byBill(billId),
                        payments = repositories.payments.byBill(billId),
                    ),
                )
            }
        return StoredBill(promotionAmount, deductions, vatTotals, kassenbeleg)
    }

    /** Bills one 19 % item and one 7 % item with a bill-wide 10 % promotion; hands the stored bill to [check]. */
    private fun billWithTenPercent(
        price19: String,
        price7: String,
        billAmount: String,
        payment: String,
        check: (StoredBill) -> Unit,
    ) = testDbApp(
        setupData = { db ->
            val seed = db.seed
            val admin = seed.admin(employeeNumber = "BWR_ADM", username = "bwr_adm")
            val vats = seed.defaultVatRates()
            val cash = seed.paymentType("Cash_BWR", isCash = true)
            val tws = seed.tableWithSession("BWRPROMO", owner = admin.id)
            val category = seed.category("BWR Cat")
            val productA = seed.product(category.id, "BWR A", "BWR_A", price19)
            val productB = seed.product(category.id, "BWR B", "BWR_B", price7)
            seed.terminal(deviceId, "TERM-BILLWIDE-ROUND")

            val promotionId = seed.promotion("Happy Hour 10 %", DiscountType.PERCENTAGE, "10", PromotionScope.BILL_WIDE, admin.id)
            val itemA = seed.orderLine(tws.sessionId, productA.id, vats[0], price19)
            val itemB = seed.orderLine(tws.sessionId, productB.id, vats[1], price7)

            val response =
                runBlocking {
                    GlobalContext.get().get<BillService>().createBill(
                        employeeId = admin.id.toString(),
                        deviceId = deviceId,
                        request =
                            BillDto.CreateBillRequestDto(
                                tableSessionId = tws.sessionId,
                                orderItems = listOf(itemA, itemB),
                                billAmount = billAmount,
                                tips = "0.00",
                                payments = listOf(PaymentDto.PaymentRequest(amount = payment, paymentTypeId = cash.id)),
                                promotions = listOf(PromotionDto.PromotionApplyRequestDto(promotionId = promotionId)),
                            ),
                    )
                }
            check(db.stored(response.billId))
        },
    ) { _, _ -> }

    @Test
    fun `10 percent of 29_68 is 2_97 and the bill is payable at 26_71`() =
        billWithTenPercent("10.12", "19.56", "29.68", "26.71") { bill ->
            assertEquals(0, bill.promotionAmount.compareTo(BigDecimal("2.97")), "promotionAmount ${bill.promotionAmount.toPlainString()}")
            bill.deductions.forEach {
                assertEquals(0, it.compareTo(BigDecimal("2.97")), "deductedAmount ${it.toPlainString()}")
            }
            bill.vatTotals.forEach {
                assertTrue(it.stripTrailingZeros().scale() <= 2, "sub-cent bucket ${it.toPlainString()}")
            }
            // Σ signed Umsatz == Σ Zahlung: the cent left over by the apportionment goes to the 7 % group.
            assertEquals("Beleg^9.11_17.60_0.00_0.00_0.00^26.71:Bar", bill.kassenbeleg)
        }

    @Test
    fun `a cent-exact bill-wide percentage is unchanged`() =
        billWithTenPercent("20.00", "10.00", "30.00", "27.00") { bill ->
            assertEquals(0, bill.promotionAmount.compareTo(BigDecimal("3.00")), "promotionAmount ${bill.promotionAmount.toPlainString()}")
        }
}
