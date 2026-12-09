package org.example.project.testutils.seed

import kotlinx.coroutines.runBlocking
import org.example.project.core.auth.CapabilityBundles
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.domain.dto.voucher.VoucherDto
import org.example.project.core.domain.enums.employee.EmployeeRole
import org.example.project.features.bill.domain.service.BillService
import org.example.project.features.payment.domain.repository.PaymentTypeRepository
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.koin.core.context.GlobalContext
import java.math.BigDecimal

/**
 * `features/bill/RebookFixture` on [TestSeed], the part the voucher tests use: one sale closed through the real
 * `BillService.createBill` by a manager (EMPLOYEE tip recipient), its Storno and its Zahlartwechsel. The same business
 * rows as the H2 fixture: a shop when there is none, VAT, the closer `ZWT_M<n>`, the tenders `Bar<n>`, `EC<n>`,
 * `Gutschein<n>` and the receivable `Rechnung<n>`, a session `ZWT<n>` opened for the closer (the H2 fixture opened it
 * for its `TBL_ZWT<n>` cashier and re-owned it), a product at 1.0000 and the fiscal terminal `TERM-ZWT`. The other
 * `RebookFixture` options (owner tips, promotions, inactive tenders) come with the bill slice. Needs the app's Koin
 * running on this engine (inside `testDbApp`).
 */
class SeededRebookSales(
    private val seed: TestSeed,
    private val deviceId: String,
) {
    /** A closed sale: its bill, closer and the voucher tender it may be paid with. */
    data class Sale(
        val billId: Long,
        val closerId: String,
        val voucherTypeId: Long,
        val n: Int,
    )

    /** Which of the sale's own payment types pays it. */
    enum class Tender { CARD, CASH, VOUCHER }

    private var seq = 0

    private fun billService(): BillService = GlobalContext.get().get<BillService>()

    /** Closes one bill of [items] (price to VAT index: 0 = 19 %, 1 = 7 %) paid in full by [tender], redeeming [voucherRedeem]. */
    fun closeSale(
        tender: Tender,
        items: List<Pair<String, Int>>,
        voucherRedeem: List<VoucherDto.RedeemVoucherRequestDto> = emptyList(),
    ): Sale {
        val n = ++seq
        // One shop per database — SIMULATION signing and the TSE config both read it.
        seed.read { seed.repository<ShopInfoRepository>().first() } ?: seed.shop()
        val vats = seed.defaultVatRates()
        val closer = seed.employee(EmployeeRole.MANAGER, "ZWT_M$n", "zwt_m$n")
        val cash = seed.paymentType("Bar$n", isCash = true)
        val card = seed.paymentType("EC$n", isCash = false)
        val voucher = seed.paymentType("Gutschein$n", isCash = false, isVoucher = true)
        seed.write {
            seed.repository<PaymentTypeRepository>().createPaymentType("Rechnung$n", isCash = false, isActive = true, createsReceivable = true)
        }
        val session = seed.tableWithSession("ZWT$n", owner = closer.id, training = closer.trainingMode)
        val category = seed.category("ZWT Cat $n")
        val product = seed.product(category.id, "ZWT Product $n", "ZWT_P$n", "1.0000")
        seed.fiscalTerminal(deviceId, "TERM-ZWT")
        val itemIds = items.map { (price, vatIndex) -> seed.orderItem(session.sessionId, product.id, price, vats[vatIndex]) }
        val paid = items.fold(BigDecimal.ZERO) { acc, (price, _) -> acc + BigDecimal(price) }
        val tenderTypeId =
            when (tender) {
                Tender.CARD -> card.id
                Tender.CASH -> cash.id
                Tender.VOUCHER -> voucher.id
            }
        val billId =
            runBlocking {
                billService()
                    .createBill(
                        employeeId = closer.id.toString(),
                        deviceId = deviceId,
                        request =
                            BillDto.CreateBillRequestDto(
                                tableSessionId = session.sessionId,
                                orderItems = itemIds,
                                billAmount = paid.toPlainString(),
                                tips = "0.00",
                                payments = listOf(PaymentDto.PaymentRequest(amount = paid.toPlainString(), paymentTypeId = tenderTypeId)),
                                voucherRedeem = voucherRedeem,
                            ),
                    ).billId
            }
        return Sale(billId, closer.id.toString(), voucher.id, n)
    }

    fun storno(sale: Sale) = runBlocking { billService().deleteBill(sale.closerId, deviceId, sale.billId.toString(), "Tip test storno") }

    /** Zahlartwechsel of [sale] by its closer, holding a manager's bundle (the closer's role). */
    fun rebook(
        sale: Sale,
        request: BillDto.RebookRequestDto,
    ): BillDto.BillResponseDto =
        runBlocking {
            billService().rebookBill(sale.closerId, deviceId, sale.billId.toString(), request, CapabilityBundles.forRole(EmployeeRole.MANAGER))
        }
}
