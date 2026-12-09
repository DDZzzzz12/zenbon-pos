package org.example.project.testutils.seed.sales

import kotlinx.coroutines.runBlocking
import org.example.project.core.auth.CapabilityBundles
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.features.bill.domain.service.BillService
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.decimal
import org.example.project.testutils.seed.fiscalTerminal
import org.example.project.utils.formatter.currentTimeStamp
import org.koin.core.context.GlobalContext
import java.math.BigDecimal
import java.util.UUID

/**
 * `features/bill/RebillFixture` on TestDb (step 5 S4e): one real table, billed through the REAL bill service, for the
 * re-bill tests: ordered lines, partial bills, "re-open the table" Stornos (`restoreSession = true`) and the bills that
 * settle the handed-back copies. Needs the app's Koin running on this engine (inside `testDbApp`).
 *
 * Lines are ordered through an order parent on purpose — a re-opening Storno hands back only lines that came from an
 * order (or were themselves handed back), exactly as in production. The order row is written by the row builder with
 * the H2 fixture's values (number `ORD-<tag>-<n>`, now, the lines' total, CONFIRMED, no till), the lines through the
 * repository. Same business rows in the same order as the H2 fixture.
 */
class SeededRebillFixture(
    private val db: TestDbScope,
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

    private val seed get() = db.seed

    private fun billService(): BillService = GlobalContext.get().get<BillService>()

    /** Shop, staff, tender, product, a fiscal terminal and the table with its open session. */
    fun seed(): SeededRebillFixture {
        seed.read { seed.repository<ShopInfoRepository>().first() } ?: seed.shop()
        vatId = seed.defaultVatRates().first()
        managerId = seed.manager(employeeNumber = "${tag}_MGR", username = "${tag.lowercase()}_mgr").id.toString()
        cashTypeId = seed.paymentType("${tag}_Bar", isCash = true).id
        cardTypeId = seed.paymentType("${tag}_EC", isCash = false).id
        val category = seed.category("${tag}_Cat")
        productId = seed.product(category.id, "${tag}_Food", "${tag}_F").id
        seed.fiscalTerminal(deviceId, "$tag-CLIENT")
        sessionId = seed.tableWithSession("${tag}_T").sessionId
        return this
    }

    /** Orders one line per price on the table. Returns the new lines' ids. */
    fun order(vararg prices: String): List<Long> {
        val order =
            seed.historicOrder(
                sessionId = sessionId,
                employeeId = UUID.fromString(managerId),
                orderNumber = "ORD-$tag-${++orderSeq}",
                orderTime = currentTimeStamp(),
                orderTotal = prices.fold(BigDecimal.ZERO) { acc, p -> acc + BigDecimal(p) }.toPlainString(),
            )
        return prices.map { price -> seed.orderLine(sessionId, productId, vatId, price, orderId = order) }
    }

    /** Bills [itemIds] in cash, for exactly their total. Returns the bill id. */
    fun bill(itemIds: List<Long>): Long {
        val total =
            itemIds
                .fold(BigDecimal.ZERO) { acc, id ->
                    acc +
                        (
                            db.sql
                                .rows("SELECT final_price FROM t_order_item WHERE id = ?", id)
                                .single()
                                .decimal("final_price")
                        )
                }.setScale(2)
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
            val role = seed.employeeByUsername("${tag.lowercase()}_mgr").role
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
