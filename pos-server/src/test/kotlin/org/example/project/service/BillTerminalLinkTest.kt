package org.example.project.service

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.domain.enums.bill.TipRecipient
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.bill.domain.service.BillService
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.sales.SeededRebookFixture
import org.example.project.testutils.seed.services.billTerminalClientId
import org.example.project.testutils.seed.services.stornoBillId
import org.example.project.testutils.seed.terminal
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import kotlin.test.assertEquals

/**
 * A3 Task 3: `bill.terminal` must be persisted on the bill created by `createBill`, AND on the
 * reversal bill produced by `deleteBill` — and on both Belege of a Zahlartwechsel (`rebookBill`), so `TsePendingSweeper` — which reads
 * `bill.terminal?.clientId` to rebuild the signing client for a stranded PENDING bill — is not
 * permanently inert. Before this fix, each call site resolved the terminal only to derive the TSE
 * `clientId` inline and discarded the entity, so `bill.terminal` stayed NULL for every bill/reversal
 * ever created. On TestDb.
 */
@Tag("testdb")
@DisplayName("Bill.terminal is persisted on create/delete/rebook (repairs TsePendingSweeper)")
class BillTerminalLinkTest {
    private val deviceId = "btl-device"
    private val terminalClientId = "BTL-CLIENT"

    // BillNumberTracker is a JVM-global singleton; deleteBill reserves a bill number that is only
    // released on failure, so a leaked reservation from one test would collide with the
    // deterministic "RE-yyMMdd-N" number the next test (fresh DB) re-derives.
    @AfterEach
    fun resetBillNumberTracker() = BillNumberTracker.clearAll()

    private fun seedTerminal(db: TestDbScope) = db.seed.terminal(deviceId = deviceId, clientId = terminalClientId)

    /**
     * Seeds a single 20.00@19% OPEN item on a fresh table session owned by [admin]; returns (itemId, sessionId). The
     * session is opened for the admin directly (the H2 fixture opened it for the table's cashier and re-owned it).
     */
    private fun seedOrderItem(
        db: TestDbScope,
        admin: EmployeeRecord,
        tableSuffix: String,
    ): Pair<Long, Long> {
        val vat19 = db.seed.defaultVatRates().first()
        val tws = db.seed.tableWithSession("BTL_$tableSuffix", owner = admin.id)
        val category = db.seed.category("BTL Cat $tableSuffix")
        val product = db.seed.product(category.id, name = "BTL Product $tableSuffix", productNumber = "BTL_$tableSuffix", price = "20.0000")
        val itemId = db.seed.orderItem(tws.sessionId, product.id, "20.00", vat19, ItemStatus.OPEN)
        return itemId to tws.sessionId
    }

    private fun createBill(
        admin: EmployeeRecord,
        sessionId: Long,
        itemId: Long,
        cashTypeId: Long,
    ) = runBlocking {
        GlobalContext.get().get<BillService>().createBill(
            employeeId = admin.id.toString(),
            deviceId = deviceId,
            request =
                BillDto.CreateBillRequestDto(
                    tableSessionId = sessionId,
                    orderItems = listOf(itemId),
                    billAmount = "20.00",
                    tips = "0.00",
                    payments = listOf(PaymentDto.PaymentRequest(amount = "20.00", paymentTypeId = cashTypeId)),
                ),
        )
    }

    @Test
    fun `createBill links the resolved terminal onto the bill`() =
        testDbApp(
            setupData = { db ->
                val admin = db.seed.admin(employeeNumber = "BTL_C", username = "btl_c")
                val cash = db.seed.paymentType("Cash_C", isCash = true)
                val (itemId, sessionId) = seedOrderItem(db, admin, "C")
                seedTerminal(db)

                val response = createBill(admin, sessionId, itemId, cash.id)

                assertEquals(
                    terminalClientId,
                    db.billTerminalClientId(response.billId),
                    "bill.terminal must be set to the terminal resolved via deviceId at creation",
                )
            },
        ) { _, _ -> }

    @Test
    fun `deleteBill links the resolved terminal onto the reverse bill`() =
        testDbApp(
            setupData = { db ->
                val admin = db.seed.admin(employeeNumber = "BTL_D", username = "btl_d")
                val cash = db.seed.paymentType("Cash_D", isCash = true)
                val (itemId, sessionId) = seedOrderItem(db, admin, "D")
                seedTerminal(db)

                val billId = createBill(admin, sessionId, itemId, cash.id).billId

                runBlocking {
                    GlobalContext.get().get<BillService>().deleteBill(
                        employeeId = admin.id.toString(),
                        deviceId = deviceId,
                        billId = billId.toString(),
                        deletingReason = "terminal-link regression test",
                    )
                }

                assertEquals(
                    terminalClientId,
                    db.billTerminalClientId(db.stornoBillId(billId)),
                    "the reverse bill created by deleteBill must also carry the resolved terminal",
                )
            },
        ) { _, _ -> }

    @Test
    fun `rebookBill links the resolved terminal onto the Storno and the Neubuchung`() =
        testDbApp { _, db ->
            val fixture = SeededRebookFixture(db.seed, "btl-rebook-device")
            val sale = fixture.closeSale(TipRecipient.EMPLOYEE)

            val rebooked =
                fixture.rebook(
                    sale,
                    BillDto.RebookRequestDto(
                        payments = listOf(PaymentDto.PaymentRequest(amount = "23.00", paymentTypeId = sale.cashTypeId)),
                        tips = "0.00",
                    ),
                )

            assertEquals("TERM-ZWT", db.billTerminalClientId(db.stornoBillId(sale.billId)), "the Storno carries the resolved terminal")
            assertEquals("TERM-ZWT", db.billTerminalClientId(rebooked.billId), "the Neubuchung carries it too")
        }
}
