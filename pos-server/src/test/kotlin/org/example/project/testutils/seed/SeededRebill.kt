package org.example.project.testutils.seed

import kotlinx.coroutines.runBlocking
import org.example.project.core.auth.CapabilityBundles
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.order.OrderStatus
import org.example.project.features.bill.domain.service.BillService
import org.example.project.utils.formatter.currentTimeStamp
import org.koin.core.context.GlobalContext
import java.math.BigDecimal

/**
 * `features/bill/RebillFixture` on a [FiscalTestDb] (step 5, S4b): one real table, billed through the app's
 * [BillService] (so it needs a running `testApp` on the database's engine), for the re-bill tests — ordered lines,
 * partial bills, "re-open the table" Stornos and the bills that settle the handed-back copies. The same rows in the
 * same order as the H2 fixture; the order and its lines are hand-shaped rows (a CONFIRMED order with no signing), the
 * rest goes through the repositories.
 */
class SeededRebill(
    private val db: FiscalTestDb,
    private val deviceId: String,
    private val tag: String,
) {
    lateinit var managerId: String
        private set
    var sessionId: Long = 0
        private set
    private var cashTypeId: Long = 0
    private var cardTypeId: Long = 0
    private var productId: Long = 0
    private var vatId: String = ""
    private var orderSeq = 0

    private fun billService(): BillService = GlobalContext.get().get<BillService>()

    /** Shop, staff, tender, product, a fiscal terminal and the table with its open session. */
    fun seed(): SeededRebill {
        db.seed.firstShopOrNull() ?: db.seed.shop()
        vatId = db.seed.defaultVatRates().first()
        managerId =
            db.seed
                .manager(employeeNumber = "${tag}_MGR", username = "${tag.lowercase()}_mgr")
                .id
                .toString()
        cashTypeId = db.seed.paymentType("${tag}_Bar", isCash = true).id
        cardTypeId = db.seed.paymentType("${tag}_EC", isCash = false).id
        val category = db.seed.category("${tag}_Cat")
        productId = db.seed.createProduct(categoryId = category.id, productName = "${tag}_Food", productNumber = "${tag}_F").id
        SeededTippedDay.fiscalTerminal(db.seed, deviceId, "$tag-CLIENT")
        sessionId = db.seed.tableSession("${tag}_T").sessionId
        return this
    }

    /** Orders one line per price on the table. Returns the new lines' ids. */
    fun order(vararg prices: String): List<Long> {
        val order =
            db.fiscal.order(
                orderNumber = "ORD-$tag-${++orderSeq}",
                employeeId = java.util.UUID.fromString(managerId),
                tableSessionId = sessionId,
                orderTime = currentTimeStamp(),
                orderTotal = prices.fold(BigDecimal.ZERO) { acc, p -> acc + BigDecimal(p) },
                orderStatus = OrderStatus.CONFIRMED,
            )
        return prices.map { price ->
            db.fiscal.orderItem(
                orderId = order,
                sessionId = sessionId,
                productId = productId,
                unitPrice = BigDecimal(price),
                finalPrice = BigDecimal(price),
                itemStatus = ItemStatus.OPEN,
                vatId = vatId,
                discount = BigDecimal.ONE,
                customPrice = false,
                takeAway = false,
                transferred = false,
            )
        }
    }

    /** Bills [itemIds] in cash, for exactly their total. Returns the bill id. */
    fun bill(itemIds: List<Long>): Long {
        val total =
            itemIds
                .fold(BigDecimal.ZERO) { acc, id -> acc + BigDecimal(db.sql.string("SELECT final_price FROM t_order_item WHERE id = ?", id)) }
                .setScale(2)
                .toPlainString()
        return runBlocking {
            billService()
                .createBill(
                    employeeId = managerId,
                    deviceId = deviceId,
                    request =
                        BillDto.CreateBillRequestDto(
                            tableSessionId = sessionId,
                            orderItems = itemIds,
                            billAmount = total,
                            payments = listOf(PaymentDto.PaymentRequest(amount = total, paymentTypeId = cashTypeId)),
                        ),
                ).billId
        }
    }

    /** Storno with "Tisch zur Neuabrechnung wieder öffnen": the items come back to the table. */
    fun stornoReopen(billId: Long) =
        runBlocking {
            billService().deleteBill(
                employeeId = managerId,
                deviceId = deviceId,
                billId = billId.toString(),
                deletingReason = "Falsch gebucht",
                restoreSession = true,
            )
        }

    /** Zahlartwechsel of [billId] (paid [amount] in cash) to card, through the real service. Returns the Neubuchung. */
    fun rebookToCard(
        billId: Long,
        amount: String,
    ): BillDto.BillResponseDto =
        runBlocking {
            val role = db.seed.employeeById(java.util.UUID.fromString(managerId)).role
            billService().rebookBill(
                managerId,
                deviceId,
                billId.toString(),
                BillDto.RebookRequestDto(payments = listOf(PaymentDto.PaymentRequest(amount = amount, paymentTypeId = cardTypeId))),
                CapabilityBundles.forRole(role),
            )
        }

    /** The open, unbilled copies a re-opening Storno of [originalId] handed back, by id. */
    fun handedBackFrom(originalId: Long): List<Long> =
        db.sql.longs("SELECT id FROM t_order_item WHERE duplicated_from_bill_id = ? AND bill_id IS NULL ORDER BY id", originalId)
}
