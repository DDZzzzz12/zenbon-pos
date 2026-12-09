package org.example.project.features.bill

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.domain.enums.rTable.TableStatus
import org.example.project.core.domain.enums.voucher.VoucherStatus
import org.example.project.core.error.PosErrorCode
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.bill.domain.service.BillService
import org.example.project.features.voucher.domain.models.NewVoucher
import org.example.project.features.voucher.domain.repository.VoucherRepository
import org.example.project.infrastructure.errors.PosException
import org.example.project.money.Decimal
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.bool
import org.example.project.testutils.seed.long
import org.example.project.testutils.seed.longOrNull
import org.example.project.testutils.seed.openSession
import org.example.project.testutils.seed.sales.historicOrder
import org.example.project.testutils.seed.sales.orderLine
import org.example.project.testutils.seed.terminal
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A Storno re-opens the bill's completed table session and makes it the table's `currentSession`
 * again. If the table was freed after the sale and NEW guests now sit there, that overwrote their
 * session and hid it from the floor plan. Now a re-opening Storno is refused (409
 * TABLE_HAS_ACTIVE_SESSION) and the till can Storno without re-opening (`restoreSession = false`).
 *
 * On TestDb (step 5 S4e): seeded through the repositories (the order parent with the row builder), read with SQL.
 */
@Tag("testdb")
class StornoRestoreSessionGuardTest {
    private val deviceId = "storno-guard-device"

    private class Fixture(
        val db: TestDbScope,
        val service: BillService,
        val managerId: String,
        val tableId: Long,
        val oldSessionId: Long,
        val billId: Long,
        val voucherId: Long,
    )

    @AfterEach
    fun tearDown() {
        BillNumberTracker.clearAll()
    }

    /** One ordered food line plus one sold voucher, paid in full: the session completes, the table frees. */
    private fun TestDbScope.seedPaidTable(tag: String): Fixture {
        val manager = seed.manager(employeeNumber = "${tag}_MGR", username = "${tag.lowercase()}_mgr")
        val category = seed.category("${tag}_Cat")
        val food = seed.product(category.id, "${tag}_Food", "${tag}_F")
        val voucherArticle = seed.product(category.id, "Gutschein", "VOU")
        val vat = seed.defaultVatRates().first()
        val cash = seed.paymentType("${tag}_Cash")
        val tws = seed.tableWithSession("${tag}_T")
        seed.terminal(deviceId, "$tag-CLIENT")
        // Only items with a parent order are duplicated for re-billing.
        val order = seed.historicOrder(tws.sessionId, manager.id, "ORD-$tag-1", currentTimeStamp(), "20.0000")
        val foodItem = seed.orderLine(tws.sessionId, food.id, vat, "10.00", orderId = order)
        val voucherItem = seed.orderLine(tws.sessionId, voucherArticle.id, vat, "10.00", orderId = order)
        val voucherId = seed.write { seed.repository<VoucherRepository>().create(NewVoucher("G-$tag-0001", voucherItem, Decimal.parse("10.00"))).id }
        val service = GlobalContext.get().get<BillService>()
        val bill =
            runBlocking {
                service.createBill(
                    employeeId = manager.id.toString(),
                    deviceId = deviceId,
                    request =
                        BillDto.CreateBillRequestDto(
                            tableSessionId = tws.sessionId,
                            orderItems = listOf(foodItem, voucherItem),
                            billAmount = "20.00",
                            payments = listOf(PaymentDto.PaymentRequest(amount = "20.00", paymentTypeId = cash.id)),
                        ),
                )
            }
        assertTrue(sessionCompleted(tws.sessionId), "precondition: the bill closed the session")
        assertNull(table(tws.tableId)["current_table_session_id"], "precondition: the bill freed the table")
        return Fixture(this, service, manager.id.toString(), tws.tableId, tws.sessionId, bill.billId, voucherId)
    }

    private fun TestDbScope.sessionCompleted(sessionId: Long): Boolean =
        sql.rows("SELECT completed FROM table_session WHERE table_session_id = ?", sessionId).single().bool("completed")

    private fun TestDbScope.table(tableId: Long): Map<String, Any?> =
        sql.rows("SELECT table_status, current_table_session_id FROM r_table WHERE table_id = ?", tableId).single()

    /** New guests sit down at the freed table. Returns their session id. */
    private fun seatNewGuests(f: Fixture): Long {
        val waiter = f.db.seed.cashier(employeeNumber = "NEW_${f.tableId}", username = "new_${f.tableId}")
        return f.db.seed.openSession(f.tableId, waiter.id)
    }

    private fun Fixture.storno(restoreSession: Boolean) =
        runBlocking {
            service.deleteBill(
                employeeId = managerId,
                deviceId = deviceId,
                billId = billId.toString(),
                deletingReason = "Falsch gebucht",
                restoreSession = restoreSession,
            )
        }

    private fun Fixture.duplicatedItemCount(): Long = db.sql.long("SELECT count(*) FROM t_order_item WHERE duplicated_from_bill_id IS NOT NULL")

    private fun Fixture.reverseBills(): Long = db.sql.long("SELECT count(*) FROM bill WHERE deleted_bill_id IS NOT NULL")

    private fun Fixture.deletingReason(): String? = db.sql.string("SELECT deleting_reason FROM bill WHERE id = ?", billId)

    @Test
    fun `a re-opening storno while new guests sit at the table is refused and keeps their session current`() =
        testDbApp(
            setupData = { db ->
                val f = db.seedPaidTable("SG1")
                val newSessionId = seatNewGuests(f)

                val ex = assertFailsWith<PosException> { f.storno(restoreSession = true) }
                assertEquals(PosErrorCode.TABLE_HAS_ACTIVE_SESSION, ex.code)
                assertEquals(HttpStatusCode.Conflict, ex.httpStatus)

                val table = db.table(f.tableId)
                assertEquals(newSessionId, table.longOrNull("current_table_session_id"), "the new guests' session must stay current")
                assertEquals(TableStatus.OCCUPIED.name, table["table_status"])
                assertTrue(db.sessionCompleted(f.oldSessionId), "the old session must stay closed")
                assertNull(f.deletingReason(), "a refused storno writes nothing")
                assertEquals(0L, f.reverseBills(), "no reverse bill")
                assertEquals(0L, f.duplicatedItemCount())
            },
        ) { _, _ -> }

    @Test
    fun `a storno without re-opening while new guests sit at the table leaves their session current`() =
        testDbApp(
            setupData = { db ->
                val f = db.seedPaidTable("SG2")
                val newSessionId = seatNewGuests(f)

                f.storno(restoreSession = false)

                val table = db.table(f.tableId)
                assertEquals(newSessionId, table.longOrNull("current_table_session_id"), "the new guests' session must stay current")
                assertEquals(TableStatus.OCCUPIED.name, table["table_status"])
                assertTrue(db.sessionCompleted(f.oldSessionId), "the old session must stay closed")
                assertTrue(f.deletingReason() != null, "the bill is cancelled")
                assertEquals(1L, f.reverseBills(), "one reverse bill")
                assertEquals(
                    VoucherStatus.INVALIDATED.name,
                    db.sql.string("SELECT status FROM voucher WHERE id = ?", f.voucherId),
                    "a sold voucher that is not re-billed dies with the sale",
                )
                assertEquals(0L, f.duplicatedItemCount(), "nothing is copied for re-billing")
            },
        ) { _, _ -> }

    @Test
    fun `a re-opening storno on a free table still restores the session for re-billing`() =
        testDbApp(
            setupData = { db ->
                val f = db.seedPaidTable("SG3")

                f.storno(restoreSession = true)

                val table = db.table(f.tableId)
                assertEquals(f.oldSessionId, table.longOrNull("current_table_session_id"))
                assertEquals(TableStatus.OCCUPIED.name, table["table_status"])
                assertFalse(db.sessionCompleted(f.oldSessionId))
                val voucher =
                    db.sql
                        .rows(
                            "SELECT v.status, i.duplicated_from_bill_id FROM voucher v JOIN t_order_item i ON i.id = v.order_item_id WHERE v.id = ?",
                            f.voucherId,
                        ).single()
                assertEquals(VoucherStatus.ACTIVE.name, voucher["status"], "a re-billed voucher stays sellable")
                assertTrue(voucher["duplicated_from_bill_id"] != null, "the voucher follows its re-billed line")
                assertEquals(2L, f.duplicatedItemCount())
            },
        ) { _, _ -> }
}
