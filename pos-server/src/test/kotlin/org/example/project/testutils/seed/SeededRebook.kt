package org.example.project.testutils.seed

import kotlinx.coroutines.runBlocking
import org.example.project.core.auth.CapabilityBundles
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.domain.dto.voucher.VoucherDto
import org.example.project.core.domain.enums.bill.TipRecipient
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.features.bill.domain.service.BillService
import org.example.project.features.payment.domain.repository.PaymentTypeRepository
import org.koin.core.context.GlobalContext
import java.math.BigDecimal
import java.util.UUID

/**
 * `features/bill/RebookFixture` on a [FiscalTestDb] (step 5, S4b), only what the DSFinV-K tests use: a sale through
 * the app's [BillService] (`createBill`, so a running `testApp` on the database's engine is needed) and its
 * Zahlartwechsel (`rebookBill`). The same rows in the same order as the H2 fixture; the session is handed to the closer
 * and its lines are written as the H2 fixture wrote them (the row builder: no repository re-owns a session).
 */
class SeededRebook(
    private val db: FiscalTestDb,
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

    /** A sale beyond [closeSale]'s defaults; [voucherRedeem] must accompany [Tender.VOUCHER]. */
    data class SaleSpec(
        val recipient: TipRecipient = TipRecipient.EMPLOYEE,
        val tender: Tender = Tender.CARD,
        val items: List<Pair<String, Int>> = listOf("23.00" to 0),
        val originalTip: String = "0.00",
        val voucherRedeem: List<VoucherDto.RedeemVoucherRequestDto> = emptyList(),
    )

    private var seq = 0

    private fun billService(): BillService = GlobalContext.get().get<BillService>()

    /** One bill of [items] (price @ VAT index: 0 = 19 %, 1 = 7 %), by an admin for an OWNER tip, else by a manager. */
    fun closeSale(
        recipient: TipRecipient,
        payByCard: Boolean = true,
        items: List<Pair<String, Int>> = listOf("23.00" to 0),
        originalTip: String = "0.00",
    ): Sale = closeSale(SaleSpec(recipient, if (payByCard) Tender.CARD else Tender.CASH, items, originalTip))

    /** Closes one bill as [spec] describes, through the real `createBill`. */
    fun closeSale(spec: SaleSpec): Sale {
        val n = ++seq
        db.seed.firstShopOrNull() ?: db.seed.shop()
        val vats = db.seed.defaultVatRates()
        val closer =
            if (spec.recipient == TipRecipient.OWNER) {
                db.seed.admin(employeeNumber = "ZWT_A$n", username = "zwt_a$n")
            } else {
                db.seed.manager(employeeNumber = "ZWT_M$n", username = "zwt_m$n")
            }
        val cash = db.seed.paymentType("Bar$n", isCash = true)
        val card = db.seed.paymentType("EC$n", isCash = false)
        val voucher = db.seed.paymentType("Gutschein$n", isCash = false, isVoucher = true)
        val receivable = db.seed.paymentType("Rechnung$n", isCash = false)
        db.seed.write { db.seed.repository<PaymentTypeRepository>().updatePaymentType(receivable.id, createsReceivable = true) }
        val tws = db.seed.tableSession("ZWT$n")
        val category = db.seed.category("ZWT Cat $n")
        val product = db.seed.createProduct(category.id, "ZWT Product $n", "ZWT_P$n", BigDecimal("1.0000"))
        SeededTippedDay.fiscalTerminal(db.seed, deviceId, "TERM-ZWT")

        db.fiscal.update(
            "table_session",
            "table_session_id",
            tws.sessionId,
            arrayOf("employee_id" to closer.id, "is_training" to closer.trainingMode),
        )
        val itemIds =
            spec.items.map { (price, vatIndex) ->
                db.fiscal.orderItem(
                    sessionId = tws.sessionId,
                    productId = product.id,
                    unitPrice = BigDecimal(price),
                    finalPrice = BigDecimal(price),
                    itemStatus = ItemStatus.OPEN,
                    vatId = vats[vatIndex],
                    discount = BigDecimal.ONE,
                    customPrice = false,
                    takeAway = false,
                    transferred = false,
                )
            }
        val billAmount = spec.items.fold(BigDecimal.ZERO) { acc, (price, _) -> acc + BigDecimal(price) }
        val paid = billAmount + BigDecimal(spec.originalTip)
        val tenderTypeId =
            when (spec.tender) {
                Tender.CARD -> card.id
                Tender.CASH -> cash.id
                Tender.VOUCHER -> voucher.id
                Tender.RECEIVABLE -> receivable.id
            }
        val billId =
            runBlocking {
                billService()
                    .createBill(
                        employeeId = closer.id.toString(),
                        deviceId = deviceId,
                        request =
                            BillDto.CreateBillRequestDto(
                                tableSessionId = tws.sessionId,
                                orderItems = itemIds,
                                billAmount = billAmount.toPlainString(),
                                tips = spec.originalTip,
                                payments = listOf(PaymentDto.PaymentRequest(amount = paid.toPlainString(), paymentTypeId = tenderTypeId)),
                                voucherRedeem = spec.voucherRedeem,
                            ),
                    ).billId
            }
        return Sale(billId, closer.id.toString(), cash.id, card.id, voucher.id, n, receivable.id)
    }

    /** Zahlartwechsel of [sale] by its closer, holding their role's capability bundle, through the real service. */
    fun rebook(
        sale: Sale,
        request: BillDto.RebookRequestDto,
    ): BillDto.BillResponseDto =
        runBlocking {
            val held = CapabilityBundles.forRole(db.seed.employeeById(UUID.fromString(sale.closerId)).role)
            billService().rebookBill(sale.closerId, deviceId, sale.billId.toString(), request, held)
        }
}
