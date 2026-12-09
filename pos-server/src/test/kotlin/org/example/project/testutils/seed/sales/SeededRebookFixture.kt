package org.example.project.testutils.seed.sales

import kotlinx.coroutines.runBlocking
import org.example.project.core.auth.CapabilityBundles
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.domain.dto.promotion.PromotionDto
import org.example.project.core.domain.dto.tse.TseConfigDto
import org.example.project.core.domain.dto.voucher.VoucherDto
import org.example.project.core.domain.enums.auth.Capability
import org.example.project.core.domain.enums.bill.TipRecipient
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.features.bill.domain.service.BillService
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.fiscalTerminal
import org.koin.core.context.GlobalContext
import java.math.BigDecimal
import java.util.UUID

/**
 * `features/bill/RebookFixture` on [TestSeed], the whole of it (step 5 S4e): a sale driven through the REAL bill
 * service — `createBill` → `deleteBill` / `rebookBill` — for the Zahlartwechsel, Storno and promotion tests. Needs the
 * app's Koin running on this engine (inside `testDbApp`).
 *
 * The same business rows in the same order as the H2 fixture: a shop when there is none, VAT, the closer `ZWT_A<n>`
 * (OWNER) or `ZWT_M<n>` (EMPLOYEE), the tenders `Bar<n>`, `EC<n>`, `Gutschein<n>`, the receivable `Rechnung<n>`, the
 * table `ZWT<n>` with its `TBL_ZWT<n>` cashier, the category `ZWT Cat <n>`, the product `ZWT_P<n>` at 1.0000 and the
 * fiscal terminal `TERM-ZWT`. Where the H2 fixture opened the session for the table's cashier and then re-owned it to
 * the closer (with the closer's training flag), the session is opened for the closer directly; the receivable tender
 * is created with its flag instead of flipped afterwards, and an inactive tender is deactivated through the repository
 * (which stamps `updated_at`). No assertion reads either difference.
 */
class SeededRebookFixture(
    private val seed: TestSeed,
    private val deviceId: String,
) {
    data class Sale(
        val billId: Long,
        val closerId: String,
        val cashTypeId: Long,
        val cardTypeId: Long,
        val voucherTypeId: Long,
        /** Suffix of this sale's payment-type names: `Bar<n>`, `EC<n>`, `Gutschein<n>`, `Rechnung<n>`. */
        val n: Int,
        /** An "auf Rechnung" type (`createsReceivable`). */
        val receivableTypeId: Long = 0,
    )

    /** Which of the sale's own payment types pays it. */
    enum class Tender { CARD, CASH, VOUCHER, RECEIVABLE }

    /**
     * A sale beyond [closeSale]'s defaults. [paid] defaults to items + tip (set it when a promotion lowers the total);
     * [voucherRedeem] must accompany [Tender.VOUCHER]; [closer] replaces the fixture's own closer (its role still
     * decides the tip recipient).
     */
    data class SaleSpec(
        val recipient: TipRecipient = TipRecipient.EMPLOYEE,
        val tender: Tender = Tender.CARD,
        val items: List<Pair<String, Int>> = listOf("23.00" to 0),
        val originalTip: String = "0.00",
        val paid: String? = null,
        val voucherRedeem: List<VoucherDto.RedeemVoucherRequestDto> = emptyList(),
        val promotionIds: List<Long> = emptyList(),
        val closer: EmployeeRecord? = null,
        /** ITEM_SPECIFIC promotions: item index into [items] to a factory that creates the promotion for the sale's product (its id). */
        val itemPromotions: List<Pair<Int, (productId: Long) -> Long>> = emptyList(),
        /** Deactivates the [tender]'s payment type before the bill is created (MD-06). */
        val tenderInactive: Boolean = false,
    )

    var seq = 0
        private set

    private fun billService(): BillService = GlobalContext.get().get<BillService>()

    /**
     * Closes one bill: [items] (price @ rate index: 0 = 19 %, 1 = 7 %), an optional [originalTip], all paid by one
     * tender. The tip recipient follows the closer's role exactly as in production (ADMIN → OWNER, anyone else → EMPLOYEE).
     */
    fun closeSale(
        recipient: TipRecipient,
        payByCard: Boolean = true,
        items: List<Pair<String, Int>> = listOf("23.00" to 0),
        originalTip: String = "0.00",
    ): Sale =
        closeSale(
            SaleSpec(
                recipient = recipient,
                tender = if (payByCard) Tender.CARD else Tender.CASH,
                items = items,
                originalTip = originalTip,
            ),
        )

    /** Closes one bill as [spec] describes, through the real `createBill`. */
    fun closeSale(spec: SaleSpec): Sale {
        val n = ++seq
        // One shop per database — SIMULATION signing and the TSE config both read it.
        ensureShop()
        val vats = seed.defaultVatRates()
        val closer =
            spec.closer ?: if (spec.recipient == TipRecipient.OWNER) {
                seed.admin(employeeNumber = "ZWT_A$n", username = "zwt_a$n")
            } else {
                seed.manager(employeeNumber = "ZWT_M$n", username = "zwt_m$n")
            }
        val cash = seed.paymentType("Bar$n", isCash = true)
        val card = seed.paymentType("EC$n", isCash = false)
        val voucher = seed.paymentType("Gutschein$n", isCash = false, isVoucher = true)
        val receivable = seed.receivablePaymentType("Rechnung$n")
        val session = seed.tableWithSession("ZWT$n", owner = closer.id, training = closer.trainingMode)
        val category = seed.category("ZWT Cat $n")
        val product = seed.product(category.id, "ZWT Product $n", "ZWT_P$n", "1.0000")
        seed.fiscalTerminal(deviceId, "TERM-ZWT")
        val itemIds = spec.items.map { (price, vatIndex) -> seed.orderLine(session.sessionId, product.id, vats[vatIndex], price) }
        val billAmount = spec.items.fold(BigDecimal.ZERO) { acc, (price, _) -> acc + BigDecimal(price) }
        val paid = spec.paid?.let(::BigDecimal) ?: (billAmount + BigDecimal(spec.originalTip))
        val tenderTypeId =
            when (spec.tender) {
                Tender.CARD -> card.id
                Tender.CASH -> cash.id
                Tender.VOUCHER -> voucher.id
                Tender.RECEIVABLE -> receivable
            }
        if (spec.tenderInactive) seed.setPaymentTypeActive(tenderTypeId, false)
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
                                billAmount = billAmount.toPlainString(),
                                tips = spec.originalTip,
                                payments = listOf(PaymentDto.PaymentRequest(amount = paid.toPlainString(), paymentTypeId = tenderTypeId)),
                                voucherRedeem = spec.voucherRedeem,
                                promotions =
                                    spec.itemPromotions.map { (index, create) ->
                                        PromotionDto.PromotionApplyRequestDto(promotionId = create(product.id), orderItemId = itemIds[index])
                                    } + spec.promotionIds.map { PromotionDto.PromotionApplyRequestDto(promotionId = it) },
                            ),
                    ).billId
            }
        return Sale(billId, closer.id.toString(), cash.id, card.id, voucher.id, n, receivable)
    }

    /** Runs [block] with the shop's TSE in SIMULATION mode, so every Beleg is signed; restores DISABLED after. */
    fun <T> withSimulationTse(block: () -> T): T {
        ensureShop()
        runBlocking { ShopConfigurationManager.setTseConfig(TseConfigDto.TseConfig(mode = TseMode.SIMULATION, timeAdminPin = "86420")) }
        try {
            return block()
        } finally {
            runBlocking { ShopConfigurationManager.setTseConfig(TseConfigDto.TseConfig(mode = TseMode.DISABLED, timeAdminPin = "86420")) }
        }
    }

    fun storno(sale: Sale) = runBlocking { billService().deleteBill(sale.closerId, deviceId, sale.billId.toString(), "Tip test storno") }

    /**
     * Zahlartwechsel of [sale] by [actorId] (the closer when omitted), through the real service. [held] is what the
     * route would resolve the actor to hold; by default their role's bundle.
     */
    fun rebook(
        sale: Sale,
        request: BillDto.RebookRequestDto,
        actorId: String = sale.closerId,
        held: Set<Capability> = capabilitiesOf(actorId),
    ): BillDto.BillResponseDto = runBlocking { billService().rebookBill(actorId, deviceId, sale.billId.toString(), request, held) }

    /** The capability bundle of [employeeId]'s role — what the route resolves for a seeded group. */
    fun capabilitiesOf(employeeId: String): Set<Capability> =
        CapabilityBundles.forRole(
            seed.read { seed.repository<EmployeeRepository>().getEmployeeById(UUID.fromString(employeeId)) }?.role ?: error("no employee $employeeId"),
        )

    private fun ensureShop() {
        seed.read { seed.repository<ShopInfoRepository>().first() } ?: seed.shop()
    }
}
